package live.tomato;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@Service
class OrderService {
  final Db db; final TransactionTemplate tx;
  OrderService(Db db, TransactionTemplate tx) { this.db = db; this.tx = tx; }

  Map<String, Object> get(long id) { return db.jdbc.queryForMap("SELECT * FROM orders WHERE id=?", id); }
  Map<String, Object> lock(long id) { return db.jdbc.queryForMap("SELECT * FROM orders WHERE id=? FOR UPDATE", id); }

  static void checkAccess(User u, Map<String, Object> o) {
    String col = switch (u.role()) { case "customer" -> "customer_id"; case "restaurant" -> "restaurant_id"; case "rider" -> "rider_id"; default -> null; };
    if (col != null && (o.get(col) == null || Db.num(o.get(col)) != u.id()))
      throw new ApiException(403, "FORBIDDEN", "Not your order");
  }

  static Map<String, Object> view(Map<String, Object> o) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (String k : List.of("id", "status", "total", "paid", "customer_id", "restaurant_id", "rider_id")) m.put(k, o.get(k));
    return m;
  }

  void release(long riderId) { db.jdbc.update("UPDATE riders SET load_count=GREATEST(load_count-1,0) WHERE id=?", riderId); }

  void transition(long id, String to, User u) {
    tx.executeWithoutResult(s -> {
      var o = lock(id);
      checkAccess(u, o);
      String from = (String) o.get("status"), r = u.role();
      boolean ok = switch (to) {
        case "ACCEPTED" -> from.equals("PLACED") && r.equals("restaurant");
        case "READY" -> from.equals("ACCEPTED") && r.equals("restaurant");
        case "PICKED_UP" -> from.equals("READY") && r.equals("rider");
        case "DELIVERED" -> from.equals("PICKED_UP") && r.equals("rider");
        case "CANCELLED" -> (from.equals("PLACED") && !r.equals("rider"))
            || (from.equals("ACCEPTED") && (r.equals("restaurant") || r.equals("admin")))
            || (from.equals("READY") && r.equals("admin"));
        default -> false;
      };
      if (!ok) throw new ApiException(409, "ILLEGAL_TRANSITION", r + " cannot move " + from + " to " + to);
      if (to.equals("ACCEPTED") && !Boolean.TRUE.equals(o.get("paid")))
        throw new ApiException(409, "PAYMENT_REQUIRED", "Order is not paid yet");
      db.jdbc.update("UPDATE orders SET status=?, updated_at=? WHERE id=?", to, System.currentTimeMillis(), id);
      if (to.equals("READY"))
        db.jdbc.update("REPLACE INTO dispatch_jobs VALUES(?,?)", id, System.currentTimeMillis());
      if (to.equals("DELIVERED") || to.equals("CANCELLED")) {
        if (o.get("rider_id") != null) release(Db.num(o.get("rider_id")));
        for (var f : db.jdbc.queryForList("SELECT rider_id FROM offers WHERE order_id=? AND status='PENDING'", id))
          release(Db.num(f.get("rider_id")));
        db.jdbc.update("UPDATE offers SET status='EXPIRED' WHERE order_id=? AND status='PENDING'", id);
        db.jdbc.update("DELETE FROM dispatch_jobs WHERE order_id=?", id);
      }
    });
  }
}

@RestController
class OrderController {
  private final OrderService orders; private final Db db; private final Auth auth;
  private final ObjectMapper json = new ObjectMapper();
  @Value("${webhook.secret}") String secret;
  OrderController(OrderService orders, Db db, Auth auth) { this.orders = orders; this.db = db; this.auth = auth; }

  @PostMapping("/api/orders")
  ResponseEntity<Object> create(@RequestHeader("Idempotency-Key") String key, @RequestBody String raw, HttpServletRequest req) throws Exception {
    User u = auth.require(req, "customer");
    var b = json.readTree(raw);
    long restaurant = b.has("restaurant_id") ? b.get("restaurant_id").asLong() : b.path("restaurantId").asLong();
    var rows = db.jdbc.queryForList("SELECT * FROM restaurants WHERE id=?", restaurant);
    BigDecimal total = BigDecimal.ZERO;
    for (var i : b.path("items")) {
      int qty = i.path("qty").asInt(i.path("quantity").asInt(0));
      var price = i.path("price").decimalValue();
      if (qty <= 0 || price.signum() <= 0) throw new ApiException(400, "VALIDATION", "Each item needs positive qty and price");
      total = total.add(price.multiply(BigDecimal.valueOf(qty)));
    }
    if (key.isBlank() || key.length() > 100 || rows.isEmpty() || total.signum() == 0)
      throw new ApiException(400, "VALIDATION", "Need Idempotency-Key, a valid restaurant_id and items");
    double lat = b.has("lat") ? b.get("lat").asDouble() : (Double) rows.get(0).get("lat");
    double lng = b.has("lng") ? b.get("lng").asDouble() : (Double) rows.get(0).get("lng");
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes("UTF-8")));
    long now = System.currentTimeMillis();
    try {
      long id = db.insert("INSERT INTO orders(customer_id,restaurant_id,status,total,lat,lng,idem_key,body_hash,created_at,updated_at) VALUES(?,?,'PLACED',?,?,?,?,?,?,?)",
          u.id(), restaurant, total, lat, lng, key, hash, now, now);
      return ResponseEntity.status(201).body(OrderService.view(orders.get(id)));
    } catch (org.springframework.dao.DuplicateKeyException e) {
      var old = db.jdbc.queryForMap("SELECT * FROM orders WHERE customer_id=? AND idem_key=?", u.id(), key);
      if (!hash.equals(old.get("body_hash"))) throw new ApiException(422, "IDEMPOTENCY_MISMATCH", "Key reused with a different body");
      return ResponseEntity.ok(OrderService.view(old));
    }
  }

  @GetMapping("/api/orders/{id}")
  Map<String, Object> one(@PathVariable long id, HttpServletRequest req) {
    User u = auth.require(req);
    var o = orders.get(id);
    OrderService.checkAccess(u, o);
    return OrderService.view(o);
  }

  @PostMapping("/api/orders/{id}/status")
  Map<String, Object> status(@PathVariable long id, @RequestBody Map<String, String> b, HttpServletRequest req) {
    orders.transition(id, String.valueOf(b.get("status")), auth.require(req));
    return OrderService.view(orders.get(id));
  }

  @PostMapping("/api/payments/webhook")
  Map<String, Object> webhook(@RequestHeader("X-Signature") String sig, @RequestBody byte[] raw) throws Exception {
    boolean valid = false;
    try {
      String[] p = sig.split(",");
      String t = p[0].substring(2);
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes("UTF-8"), "HmacSHA256"));
      mac.update((t + ".").getBytes("UTF-8"));
      valid = MessageDigest.isEqual(mac.doFinal(raw), HexFormat.of().parseHex(p[1].substring(3)))
          && Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(t)) <= 300;
    } catch (RuntimeException ignored) { }
    if (!valid) throw new ApiException(401, "BAD_SIGNATURE", "Invalid or stale signature");
    var e = json.readTree(raw);
    if (!e.path("type").asText().equals("payment.succeeded") || e.path("id").asText().isBlank())
      throw new ApiException(400, "VALIDATION", "Unsupported event");
    orders.tx.executeWithoutResult(s -> {
      try { db.jdbc.update("INSERT INTO payment_events VALUES(?)", e.path("id").asText()); }
      catch (org.springframework.dao.DuplicateKeyException x) { throw new ApiException(409, "REPLAYED", "Event already processed"); }
      long id = e.path("data").path("order_id").asLong();
      var o = orders.lock(id);
      if (((BigDecimal) o.get("total")).compareTo(e.path("data").path("amount").decimalValue()) != 0)
        throw new ApiException(400, "AMOUNT_MISMATCH", "Amount does not match order total");
      db.jdbc.update("UPDATE orders SET paid=TRUE WHERE id=?", id);
    });
    return Map.of("received", true);
  }
}
