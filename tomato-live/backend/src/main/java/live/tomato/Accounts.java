package live.tomato;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;

@RestController
class AccountController implements CommandLineRunner {
  private final Db db; private final Auth auth;
  private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
  @Value("${admin.password}") String adminPassword;
  AccountController(Db db, Auth auth) { this.db = db; this.auth = auth; }

  public void run(String... args) {
    if (!adminPassword.isBlank())
      db.jdbc.update("INSERT IGNORE INTO users(email,password,role) VALUES('admin@tomato.live',?,'admin')", bcrypt.encode(adminPassword));
  }

  @PostMapping("/api/auth/register")
  Map<String, Object> register(@RequestBody Map<String, Object> b) {
    String email = String.valueOf(b.get("email")), pass = String.valueOf(b.get("password")), role = String.valueOf(b.get("role"));
    if (!email.contains("@") || email.length() > 120 || pass.length() < 8 || !List.of("customer", "restaurant", "rider").contains(role))
      throw new ApiException(400, "VALIDATION", "Need email, password (8+ chars) and role customer|restaurant|rider");
    double lat = 0, lng = 0;
    if (role.equals("restaurant")) { lat = Db.coord(b.get("lat"), 90); lng = Db.coord(b.get("lng"), 180); }
    long id;
    try { id = db.insert("INSERT INTO users(email,password,role) VALUES(?,?,?)", email, bcrypt.encode(pass), role); }
    catch (org.springframework.dao.DuplicateKeyException e) { throw new ApiException(409, "EMAIL_TAKEN", "Email already registered"); }
    if (role.equals("rider")) db.jdbc.update("INSERT INTO riders(id,capacity) VALUES(?,2)", id);
    if (role.equals("restaurant")) db.jdbc.update("INSERT INTO restaurants VALUES(?,?,?)", id, lat, lng);
    return Map.of("id", id, "token", auth.token(id, role));
  }

  @PostMapping("/api/auth/login")
  Map<String, Object> login(@RequestBody Map<String, String> b) {
    var rows = db.jdbc.queryForList("SELECT * FROM users WHERE email=?", b.get("email"));
    if (rows.isEmpty() || b.get("password") == null || !bcrypt.matches(b.get("password"), (String) rows.get(0).get("password")))
      throw new ApiException(401, "UNAUTHORIZED", "Wrong email or password");
    long id = Db.num(rows.get(0).get("id"));
    return Map.of("id", id, "token", auth.token(id, (String) rows.get(0).get("role")));
  }
}

@RestController
@ConditionalOnProperty(name = "eval.enabled", havingValue = "true")
class EvalController {
  private final Db db; private final Auth auth;
  EvalController(Db db, Auth auth) { this.db = db; this.auth = auth; }

  @PostMapping("/api/eval/actors")
  Map<String, Object> actors(@RequestBody Map<String, Object> b) {
    Map<?, ?> near = (Map<?, ?>) b.get("near");
    double lat = Db.coord(near.get("lat"), 90), lng = Db.coord(near.get("lng"), 180);
    int cap = ((Number) b.getOrDefault("rider_capacity", 2)).intValue();
    Map<String, Object> out = new LinkedHashMap<>();
    for (String role : List.of("rider", "restaurant", "customer")) {
      List<Map<String, Object>> list = new ArrayList<>();
      int n = ((Number) b.getOrDefault(role + "s", 0)).intValue();
      for (int i = 0; i < Math.min(n, 1000); i++) {
        long id = db.insert("INSERT INTO users(role) VALUES(?)", role);
        var r = ThreadLocalRandom.current();
        double a = lat + r.nextDouble(-.01, .01), o = lng + r.nextDouble(-.01, .01);
        Map<String, Object> m = new LinkedHashMap<>(Map.of("id", id, "token", auth.token(id, role)));
        if (role.equals("rider")) {
          db.jdbc.update("INSERT INTO riders(id,capacity,lat,lng,last_seen) VALUES(?,?,?,?,?)", id, cap, a, o, System.currentTimeMillis());
          m.put("capacity", cap);
        }
        if (role.equals("restaurant")) db.jdbc.update("INSERT INTO restaurants VALUES(?,?,?)", id, a, o);
        list.add(m);
      }
      out.put(role + "s", list);
    }
    return out;
  }
}
