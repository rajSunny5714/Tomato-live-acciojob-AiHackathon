package live.tomato;

import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

/** Queue worker. Lock order everywhere: order row first, then rider row. */
@Component
class DispatchWorker {
  private final OrderService orders; private final Db db;
  DispatchWorker(OrderService orders, Db db) { this.orders = orders; this.db = db; }

  @Scheduled(fixedDelay = 300)
  void poll() {
    for (Long id : db.jdbc.queryForList("SELECT order_id FROM dispatch_jobs WHERE run_at<=? ORDER BY run_at LIMIT 100", Long.class, System.currentTimeMillis())) {
      try { orders.tx.executeWithoutResult(s -> dispatch(id)); }
      catch (Exception e) { e.printStackTrace(); }
    }
  }

  private void dispatch(long id) {
    var o = orders.lock(id);
    long now = System.currentTimeMillis();
    if (!"READY".equals(o.get("status")) || o.get("rider_id") != null) {
      db.jdbc.update("DELETE FROM dispatch_jobs WHERE order_id=?", id);
      return;
    }
    for (var f : db.jdbc.queryForList("SELECT * FROM offers WHERE order_id=? AND status='PENDING'", id)) {
      if (Db.num(f.get("expires_at")) > now) { later(id, Db.num(f.get("expires_at"))); return; }
      db.jdbc.update("UPDATE offers SET status='EXPIRED' WHERE id=?", f.get("id"));
      orders.release(Db.num(f.get("rider_id")));
    }
    var r = db.jdbc.queryForMap("SELECT * FROM restaurants WHERE id=?", o.get("restaurant_id"));
    double lat = (Double) r.get("lat"), lng = (Double) r.get("lng"), d = 0.05; // about 5 km box
    // Riders who ignored this order are skipped for 2 minutes. Silent for 60s = offline.
    var near = db.jdbc.queryForList("SELECT id FROM riders WHERE last_seen>? AND load_count<capacity AND lat BETWEEN ? AND ? AND lng BETWEEN ? AND ? "
        + "AND id NOT IN (SELECT rider_id FROM offers WHERE order_id=? AND expires_at>?) ORDER BY ST_Distance_Sphere(POINT(lng,lat),POINT(?,?)) LIMIT 10",
        Long.class, now - 60_000, lat - d, lat + d, lng - d, lng + d, id, now - 120_000, lng, lat);
    for (Long rider : near) {
      // Atomic reservation: succeeds only while there is spare capacity.
      if (db.jdbc.update("UPDATE riders SET load_count=load_count+1 WHERE id=? AND load_count<capacity", rider) == 1) {
        db.jdbc.update("INSERT INTO offers(order_id,rider_id,status,expires_at) VALUES(?,?,'PENDING',?)", id, rider, now + 30_000);
        later(id, now + 30_000);
        return;
      }
    }
    later(id, now + 2_000);
  }

  private void later(long id, long at) { db.jdbc.update("UPDATE dispatch_jobs SET run_at=? WHERE order_id=?", at, id); }
}

@RestController
class RiderController {
  private final OrderService orders; private final Db db; private final Auth auth;
  RiderController(OrderService orders, Db db, Auth auth) { this.orders = orders; this.db = db; this.auth = auth; }

  private void self(long id, HttpServletRequest req) {
    if (auth.require(req, "rider").id() != id) throw new ApiException(403, "FORBIDDEN", "Not your rider id");
  }

  @PostMapping("/api/riders/{id}/location")
  Map<String, Object> location(@PathVariable long id, @RequestBody Map<String, Object> b, HttpServletRequest req) {
    self(id, req);
    db.jdbc.update("UPDATE riders SET lat=?, lng=?, last_seen=? WHERE id=?",
        Db.coord(b.get("lat"), 90), Db.coord(b.get("lng"), 180), System.currentTimeMillis(), id);
    return Map.of("ok", true);
  }

  @GetMapping("/api/riders/{id}/offers")
  Map<String, Object> offers(@PathVariable long id, HttpServletRequest req) {
    self(id, req);
    return Map.of("offers", db.jdbc.queryForList("SELECT id AS offer_id, order_id FROM offers WHERE rider_id=? AND status='PENDING' AND expires_at>?", id, System.currentTimeMillis()));
  }

  @PostMapping("/api/riders/{id}/offers/{offerId}/accept")
  Map<String, Object> accept(@PathVariable long id, @PathVariable long offerId, HttpServletRequest req) {
    self(id, req);
    long orderId = db.jdbc.queryForObject("SELECT order_id FROM offers WHERE id=? AND rider_id=?", Long.class, offerId, id);
    orders.tx.executeWithoutResult(s -> {
      var o = orders.lock(orderId);
      var f = db.jdbc.queryForMap("SELECT * FROM offers WHERE id=?", offerId);
      if ("ACCEPTED".equals(f.get("status"))) return; // client retry
      if (!"PENDING".equals(f.get("status")) || Db.num(f.get("expires_at")) <= System.currentTimeMillis()
          || o.get("rider_id") != null || !"READY".equals(o.get("status")))
        throw new ApiException(409, "OFFER_EXPIRED", "Offer is no longer available");
      db.jdbc.update("UPDATE offers SET status='ACCEPTED' WHERE id=?", offerId);
      db.jdbc.update("UPDATE orders SET rider_id=?, updated_at=? WHERE id=?", id, System.currentTimeMillis(), orderId);
      db.jdbc.update("DELETE FROM dispatch_jobs WHERE order_id=?", orderId);
    });
    return OrderService.view(orders.get(orderId));
  }
}
