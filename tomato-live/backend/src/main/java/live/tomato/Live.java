package live.tomato;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
class LiveController {
  private final OrderService orders; private final Db db; private final Auth auth;
  private final Map<SseEmitter, Long> subs = new ConcurrentHashMap<>();
  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = HttpClient.newHttpClient();
  @Value("${ai.key}") String key;
  @Value("${ai.model}") String model;
  LiveController(OrderService orders, Db db, Auth auth) { this.orders = orders; this.db = db; this.auth = auth; }

  private static double km(double a, double b, double c, double d) {
    double x = Math.toRadians(d - b) * Math.cos(Math.toRadians((a + c) / 2)), y = Math.toRadians(c - a);
    return Math.sqrt(x * x + y * y) * 6371;
  }

  Map<String, Object> snapshot(long id) {
    var o = orders.get(id);
    String s = (String) o.get("status");
    Map<String, Object> m = new LinkedHashMap<>(Map.of("order_id", id, "status", s));
    Long eta = null;
    if (o.get("rider_id") != null && (s.equals("READY") || s.equals("PICKED_UP"))) {
      var r = db.jdbc.queryForMap("SELECT lat,lng,last_seen FROM riders WHERE id=?", o.get("rider_id"));
      if (r.get("lat") != null) {
        double lat = (Double) r.get("lat"), lng = (Double) r.get("lng"), oa = (Double) o.get("lat"), ob = (Double) o.get("lng");
        m.put("rider", Map.of("lat", lat, "lng", lng, "stale", System.currentTimeMillis() - Db.num(r.get("last_seen")) > 60_000));
        double dist;
        if (s.equals("PICKED_UP")) dist = km(lat, lng, oa, ob);
        else {
          var p = db.jdbc.queryForMap("SELECT lat,lng FROM restaurants WHERE id=?", o.get("restaurant_id"));
          double pa = (Double) p.get("lat"), pb = (Double) p.get("lng");
          dist = km(lat, lng, pa, pb) + km(pa, pb, oa, ob);
        }
        eta = Math.round(dist / 20.0 * 3600); // assumes 20 km/h
      }
    }
    m.put("eta_seconds", eta);
    long age = (System.currentTimeMillis() - Db.num(o.get("updated_at"))) / 60_000;
    String delay = "ON_TRACK";
    if (s.equals("PLACED") && !Boolean.TRUE.equals(o.get("paid"))) delay = "AWAITING_PAYMENT";
    else if (s.equals("PLACED") && age >= 5) delay = "RESTAURANT_NOT_ACCEPTING";
    else if (s.equals("ACCEPTED") && age >= 20) delay = "KITCHEN_SLOW";
    else if (s.equals("READY") && o.get("rider_id") == null && age >= 2) delay = "NO_RIDER_AVAILABLE";
    else if ((s.equals("READY") || s.equals("PICKED_UP")) && age >= 30) delay = "RIDER_SLOW";
    m.put("delay_reason", delay);
    m.put("minutes_in_status", age);
    return m;
  }

  @GetMapping(value = "/api/orders/{id}/track", produces = "text/event-stream")
  SseEmitter track(@PathVariable long id, HttpServletRequest req) {
    OrderService.checkAccess(auth.require(req), orders.get(id));
    var e = new SseEmitter(0L);
    e.onCompletion(() -> subs.remove(e));
    e.onError(x -> subs.remove(e));
    subs.put(e, id);
    send(e, id);
    return e;
  }

  @Scheduled(fixedDelay = 2000)
  void push() { subs.forEach(this::send); }

  private void send(SseEmitter e, long id) {
    try { e.send(SseEmitter.event().name("update").data(snapshot(id))); }
    catch (Exception x) { subs.remove(e); }
  }

  @GetMapping("/api/ops/delays")
  List<Map<String, Object>> delays(HttpServletRequest req) {
    auth.require(req, "admin");
    return db.jdbc.queryForList("SELECT id FROM orders WHERE status NOT IN ('DELIVERED','CANCELLED') LIMIT 200", Long.class)
        .stream().map(this::snapshot).filter(m -> !m.get("delay_reason").equals("ON_TRACK")).toList();
  }

  @PostMapping("/api/support/ask")
  Map<String, Object> ask(@RequestBody Map<String, Object> b, HttpServletRequest req) {
    User u = auth.require(req, "customer", "admin");
    Object oid = b.getOrDefault("order_id", b.get("orderId"));
    if (!(oid instanceof Number) || !(b.get("question") instanceof String q) || q.length() > 500)
      throw new ApiException(400, "VALIDATION", "Need order_id and question");
    long id = ((Number) oid).longValue();
    OrderService.checkAccess(u, orders.get(id));
    var facts = snapshot(id);
    String answer = "Order " + id + " is " + facts.get("status") + ". Delay reason: " + facts.get("delay_reason")
        + (facts.get("eta_seconds") == null ? "." : ". ETA about " + facts.get("eta_seconds") + " seconds.");
    String source = "template";
    if (!key.isBlank()) try { answer = llm(q, id); source = "llm_tool_call"; } catch (Exception e) { e.printStackTrace(); }
    return Map.of("answer", answer, "source", source, "facts", facts);
  }

  /** The model must call the tool; the server fixes the order id, so it cannot read other orders. */
  private String llm(String question, long id) throws Exception {
    ObjectNode body = json.createObjectNode().put("model", model).put("max_tokens", 1000);
    body.put("system", "You are food delivery support. Always call get_order_status first. State only facts from its result and never invent a status, time or cause.");
    var tool = body.putArray("tools").addObject().put("name", "get_order_status").put("description", "Status, ETA and delay reason of the customer's order");
    tool.putObject("input_schema").put("type", "object").putObject("properties");
    var messages = body.putArray("messages");
    messages.addObject().put("role", "user").put("content", question);
    body.putObject("tool_choice").put("type", "tool").put("name", "get_order_status");
    for (int turn = 0; turn < 3; turn++) {
      var request = HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages")).timeout(Duration.ofSeconds(20))
          .header("x-api-key", key).header("anthropic-version", "2023-06-01").header("content-type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
      var res = http.send(request, HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() != 200) throw new IllegalStateException(res.body());
      JsonNode content = json.readTree(res.body()).path("content");
      var results = json.createArrayNode();
      for (var c : content)
        if (c.path("type").asText().equals("tool_use"))
          results.addObject().put("type", "tool_result").put("tool_use_id", c.path("id").asText()).put("content", json.writeValueAsString(snapshot(id)));
      if (results.isEmpty()) {
        for (var c : content) if (c.path("type").asText().equals("text")) return c.path("text").asText();
        break;
      }
      messages.addObject().put("role", "assistant").set("content", content);
      messages.addObject().put("role", "user").set("content", results);
      body.remove("tool_choice");
    }
    throw new IllegalStateException("No answer from model");
  }
}
