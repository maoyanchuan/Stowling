package dev.stowling.v2.api;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.stowling.v2.api.V2ControlServer.RequestFailure;
import static dev.stowling.v2.api.V2ControlServer.object;
import static dev.stowling.v2.api.V2ControlServer.requireEmpty;
import static dev.stowling.v2.api.V2ControlServer.requireMethod;
import static dev.stowling.v2.api.V2ControlServer.sendJson;
import static dev.stowling.v2.api.V2ControlServer.uuid;

final class WebAuthHttp {
    private static final Set<String> PUBLIC_FILES = Set.of("/login.html", "/login.js", "/theme.js",
            "/styles.css", "/workbench.css", "/auth.css", "/icon.png", "/common.js");
    private static final Map<String, String> AUTH_METHODS = Map.of("/v1/auth/session", "GET",
            "/v1/auth/login", "POST", "/v1/auth/setup", "POST", "/v1/auth/logout", "POST");
    private static final String USERS = "/v1/admin/users";
    private static final String COOKIE = "stowling_session=";
    private final WebAuthStore store;

    WebAuthHttp(WebAuthStore store) { this.store = store; }

    static String token(HttpExchange exchange) {
        for (String header : exchange.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            for (String part : header.split(";")) {
                String cookie = part.trim();
                if (cookie.startsWith(COOKIE)) return cookie.substring(COOKIE.length());
            }
        }
        return null;
    }

    boolean gate(HttpExchange exchange, String path, String method, WebAuthStore.User user) throws IOException {
        if (!store.enabled) {
            if (path.equals("/login.html") || path.equals("/accounts.html")) {
                redirect(exchange, "/index.html");
                return false;
            }
            return true;
        }
        if (Set.of("POST", "PUT", "DELETE", "PATCH").contains(method)
                && !List.of("web").equals(exchange.getRequestHeaders().get("X-Stowling-Client"))) {
            throw new RequestFailure(403, "csrf_required", "写入请求需要 X-Stowling-Client: web");
        }
        if (user == null && !method.equals(AUTH_METHODS.get(path))
                && !(PUBLIC_FILES.contains(path) && (method.equals("GET") || method.equals("HEAD")))) {
            if (path.equals("/") || path.endsWith(".html") && !path.startsWith("/v1/")) {
                redirect(exchange, "/login.html");
            } else {
                requireLogin(exchange);
            }
            return false;
        }
        if (user != null && !user.admin() && path.equals("/accounts.html")) {
            redirect(exchange, "/index.html");
            return false;
        }
        return true;
    }

    void requireLogin(HttpExchange exchange) throws IOException {
        sendJson(exchange, 401, Map.of("error", Map.of("code", "auth_required", "message", "请先登录"),
                "setupRequired", store.setupRequired()));
    }

    private static void redirect(HttpExchange exchange, String target) throws IOException {
        exchange.getResponseHeaders().set("Location", target);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(302, -1);
    }

    boolean handles(String path) {
        return AUTH_METHODS.containsKey(path) || store.enabled && (path.equals(USERS) || path.startsWith(USERS + "/"));
    }

    private record SessionInfo(boolean enabled, boolean setupRequired, boolean authenticated, WebAuthStore.User user) {}
    private record Reply(int status, Object data) {}

    void handle(HttpExchange exchange, String path, String method, String body, String token) throws IOException {
        Reply reply;
        synchronized (store) {
            reply = AUTH_METHODS.containsKey(path) ? authentication(exchange, path, method, body, token)
                    : administration(path, method, body, store.user(token));
        }
        sendJson(exchange, reply.status, reply.data);
    }

    private Reply authentication(HttpExchange exchange, String path, String method, String body, String token) throws IOException {
        requireMethod(method, AUTH_METHODS.get(path));
        if (path.equals("/v1/auth/session")) {
            requireEmpty(body);
            if (!store.enabled) return new Reply(200, Map.of("enabled", false, "authenticated", false, "setupRequired", false));
        } else {
            if (!store.enabled) throw new RequestFailure(403, "auth_disabled", "账号认证未开启");
            if (path.equals("/v1/auth/logout")) {
                requireEmpty(body);
                store.logout(token);
                cookie(exchange, "", 0);
                return new Reply(200, Map.of("ok", true));
            }
            token = path.equals("/v1/auth/setup") ? store.setup(body) : store.login(object(body));
            cookie(exchange, token, WebAuthStore.SESSION_SECONDS);
        }
        var user = store.user(token);
        return new Reply(path.equals("/v1/auth/setup") ? 201 : 200,
                new SessionInfo(true, store.setupRequired(), user != null, user));
    }

    private static void cookie(HttpExchange exchange, String token, int seconds) {
        String secure = "https".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto")) ? "; Secure" : "";
        exchange.getResponseHeaders().add("Set-Cookie", COOKIE + token
                + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=" + seconds + secure);
    }

    private Reply administration(String path, String method, String body, WebAuthStore.User user) throws IOException {
        if (user == null || !user.admin()) throw WebAccess.forbidden();
        if (path.equals(USERS)) {
            if (method.equals("GET")) {
                requireEmpty(body);
                return new Reply(200, Map.of("users", store.users(), "schema", WebPermissions.schema()));
            }
            requireMethod(method, "POST");
            return new Reply(201, store.create(object(body), false));
        }
        String suffix = path.substring(USERS.length() + 1);
        if (suffix.endsWith("/revoke-sessions")) {
            requireMethod(method, "POST");
            requireEmpty(body);
            store.revoke(uuid(suffix.substring(0, suffix.lastIndexOf('/'))));
        } else {
            var id = uuid(suffix);
            if (method.equals("PUT")) return new Reply(200, store.update(id, object(body)));
            requireMethod(method, "DELETE");
            requireEmpty(body);
            store.delete(id, user);
        }
        return new Reply(200, Map.of("ok", true));
    }
}
