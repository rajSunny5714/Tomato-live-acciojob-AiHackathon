package live.tomato;

import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

class ApiException extends RuntimeException {
  final int status; final String code;
  ApiException(int status, String code, String message) { super(message); this.status = status; this.code = code; }
}

@RestControllerAdvice
class Errors {
  @ExceptionHandler(Exception.class)
  ResponseEntity<Object> handle(Exception e) {
    int s = 500; String code = "INTERNAL", msg = "Unexpected error";
    if (e instanceof ApiException a) { s = a.status; code = a.code; msg = a.getMessage(); }
    else if (e instanceof org.springframework.web.ErrorResponse r) { s = r.getStatusCode().value(); code = "BAD_REQUEST"; msg = e.getMessage(); }
    else if (e instanceof org.springframework.http.converter.HttpMessageNotReadableException) { s = 400; code = "BAD_REQUEST"; msg = "Invalid JSON body"; }
    else if (e instanceof org.springframework.web.method.annotation.MethodArgumentTypeMismatchException) { s = 400; code = "BAD_REQUEST"; msg = "Invalid parameter"; }
    else if (e instanceof org.springframework.dao.EmptyResultDataAccessException) { s = 404; code = "NOT_FOUND"; msg = "Not found"; }
    else e.printStackTrace();
    return ResponseEntity.status(s).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
        .body(Map.of("error", Map.of("code", code, "message", String.valueOf(msg))));
  }
}

record User(long id, String role) {}

@Component
class Auth {
  private final SecretKey key;
  Auth(@Value("${jwt.secret}") String secret) { key = Keys.hmacShaKeyFor(secret.getBytes()); }

  String token(long id, String role) {
    return Jwts.builder().subject("" + id).claim("role", role)
        .expiration(new Date(System.currentTimeMillis() + 86_400_000)).signWith(key).compact();
  }

  User require(HttpServletRequest req, String... roles) {
    String h = req.getHeader("Authorization");
    String t = h != null && h.startsWith("Bearer ") ? h.substring(7) : req.getParameter("token");
    User u;
    try {
      Claims c = Jwts.parser().verifyWith(key).build().parseSignedClaims(t).getPayload();
      u = new User(Long.parseLong(c.getSubject()), c.get("role", String.class));
    } catch (Exception e) { throw new ApiException(401, "UNAUTHORIZED", "Missing or invalid token"); }
    if (roles.length > 0 && !List.of(roles).contains(u.role()))
      throw new ApiException(403, "FORBIDDEN", "Role not allowed");
    return u;
  }
}

@Component
class Db {
  final JdbcTemplate jdbc;
  Db(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  long insert(String sql, Object... args) {
    var keys = new GeneratedKeyHolder();
    jdbc.update(con -> {
      var ps = con.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
      for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
      return ps;
    }, keys);
    return keys.getKey().longValue();
  }

  static long num(Object o) { return ((Number) o).longValue(); }

  static double coord(Object o, double max) {
    if (o instanceof Number n && Math.abs(n.doubleValue()) <= max) return n.doubleValue();
    throw new ApiException(400, "VALIDATION", "Valid lat and lng are required");
  }
}
