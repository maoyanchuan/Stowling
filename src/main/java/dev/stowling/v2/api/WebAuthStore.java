package dev.stowling.v2.api;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import static dev.stowling.v2.api.V2ControlServer.RequestFailure;
import static dev.stowling.v2.api.V2ControlServer.array;
import static dev.stowling.v2.api.V2ControlServer.invalid;
import static dev.stowling.v2.api.V2ControlServer.jsonObject;
import static dev.stowling.v2.api.V2ControlServer.object;
import static dev.stowling.v2.api.V2ControlServer.optionalString;
import static dev.stowling.v2.api.V2ControlServer.requireFields;
import static dev.stowling.v2.api.V2ControlServer.requireFieldsAny;
import static dev.stowling.v2.api.V2ControlServer.requiredBoolean;
import static dev.stowling.v2.api.V2ControlServer.string;
import static dev.stowling.v2.api.V2ControlServer.uuid;

/** One instance per server. Account mutations reach disk before becoming visible to requests. */
public final class WebAuthStore {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITERATIONS = 120_000;
    static final int SESSION_SECONDS = 7 * 24 * 60 * 60;
    private final Path file;
    final boolean enabled;
    private Runnable changed = () -> {};

    synchronized void onChange(Runnable listener) {
        changed = listener;
    }
    private Map<UUID, Account> accounts = new LinkedHashMap<>();
    private final Map<String, Session> sessions = new HashMap<>();
    private final ArrayDeque<LoginFailure> failures = new ArrayDeque<>();

    record User(UUID id, String username, boolean admin, WebPermissions permissions) {}
    record AccountInfo(UUID id, String username, boolean admin, boolean enabled, String note,
                       String createdAt, String updatedAt, WebPermissions permissions) {
        User user() { return new User(id, username, admin, permissions); }
    }
    private record Account(AccountInfo info, String salt, String passwordHash) {}
    private record Session(UUID userId, Instant expiresAt) {}
    private record LoginFailure(String username, Instant at) {}

    private WebAuthStore(Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled;
    }

    static WebAuthStore disabled() { return new WebAuthStore(null, false); }

    public static synchronized WebAuthStore load(Path directory) throws IOException {
        return load(directory, false);
    }

    // The in-game setting takes precedence over the legacy flag in the account file.
    static synchronized WebAuthStore load(Path directory, boolean enable) throws IOException {
        Path file = directory.resolve("stowling-web-auth.json");
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            var store = new WebAuthStore(file, enable);
            store.persist(store.accounts);
            return store;
        }
        try {
            JsonObject json = object(Files.readString(file));
            requireFields(json, Set.of("enabled", "users"));
            boolean legacyEnabled = requiredBoolean(json, "enabled");
            var store = new WebAuthStore(file, enable || legacyEnabled);
            var names = new HashSet<String>();
            for (var item : array(json, "users")) {
                JsonObject entry = jsonObject(item, "user");
                var info = new AccountInfo(uuid(string(entry, "id")), username(entry),
                        requiredBoolean(entry, "admin"), requiredBoolean(entry, "enabled"),
                        textField(entry, "note"), Instant.parse(string(entry, "createdAt")).toString(),
                        Instant.parse(string(entry, "updatedAt")).toString(),
                        WebPermissions.parse(jsonObject(entry.get("permissions"), "permissions")));
                var account = new Account(info, string(entry, "salt"), string(entry, "passwordHash"));
                if (Base64.getDecoder().decode(account.salt).length != 16
                        || Base64.getDecoder().decode(account.passwordHash).length != 32
                        || !names.add(info.username.toLowerCase(Locale.ROOT))
                        || store.accounts.put(info.id, account) != null) {
                    throw invalid("账号记录无效");
                }
            }
            return store;
        } catch (RuntimeException e) {
            throw new IOException("无法加载 stowling-web-auth.json，控制台未启动", e);
        }
    }

    private void persist(Map<UUID, Account> next) throws IOException {
        var json = new JsonObject();
        json.addProperty("enabled", enabled);
        var users = new com.google.gson.JsonArray();
        for (var account : next.values()) {
            var entry = V2Json.gson().toJsonTree(account.info).getAsJsonObject();
            entry.addProperty("salt", account.salt);
            entry.addProperty("passwordHash", account.passwordHash);
            users.add(entry);
        }
        json.add("users", users);
        var temporary = Files.createTempFile(file.getParent(), "stowling-web-auth-", ".tmp");
        try {
            Files.writeString(temporary, V2Json.gson().toJson(json));
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        accounts = next;
        changed.run();
    }

    synchronized boolean setupRequired() {
        return enabled && accounts.values().stream().noneMatch(a -> a.info.admin && a.info.enabled);
    }

    synchronized User user(String token) {
        var session = sessions.get(token);
        if (session == null) return null;
        if (!session.expiresAt.isAfter(Instant.now())) {
            sessions.remove(token);
            return null;
        }
        return accounts.get(session.userId).info.user();
    }

    synchronized String setup(String body) throws IOException {
        if (!setupRequired()) throw new RequestFailure(403, "setup_completed", "管理员已初始化");
        var json = object(body);
        requireFields(json, Set.of("username", "password"));
        return issue(create(json, true).id);
    }

    synchronized String login(JsonObject json) {
        requireFields(json, Set.of("username", "password"));
        String inputName = textField(json, "username");
        String name = inputName.toLowerCase(Locale.ROOT);
        String password = textField(json, "password");
        var now = Instant.now();
        var cutoff = now.minusSeconds(300);
        while (!failures.isEmpty() && !failures.getFirst().at.isAfter(cutoff)) failures.removeFirst();
        if (failures.size() >= 64 || failures.stream().filter(f -> f.username.equals(name)).count() >= 8) {
            throw new RequestFailure(429, "rate_limited", "登录失败次数过多，请稍后再试");
        }
        Account account = inputName.matches("[A-Za-z0-9._-]{1,32}") ? findByName(name) : null;
        if (account == null || password.length() > 128 || !MessageDigest.isEqual(
                Base64.getDecoder().decode(account.passwordHash),
                derive(password, Base64.getDecoder().decode(account.salt)))) {
            failures.addLast(new LoginFailure(name, now));
            throw new RequestFailure(401, "invalid_credentials", "用户名或密码错误");
        }
        if (!account.info.enabled) throw new RequestFailure(403, "account_disabled", "该账号已被停用");
        failures.removeIf(f -> f.username.equals(name));
        return issue(account.info.id);
    }

    private String issue(UUID id) {
        Instant now = Instant.now();
        sessions.values().removeIf(s -> !s.expiresAt.isAfter(now));
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random(32));
        sessions.put(token, new Session(id, now.plusSeconds(SESSION_SECONDS)));
        return token;
    }

    synchronized void logout(String token) {
        if (sessions.remove(token) != null) changed.run();
    }

    synchronized void revoke(UUID id) {
        account(id);
        if (removeSessions(id)) changed.run();
    }

    private boolean removeSessions(UUID id) {
        return sessions.values().removeIf(s -> s.userId.equals(id));
    }

    synchronized List<AccountInfo> users() {
        return accounts.values().stream().map(Account::info).toList();
    }

    synchronized AccountInfo create(JsonObject json, boolean setup) throws IOException {
        requireFieldsAny(json, Set.of("username", "password", "admin", "enabled", "note", "permissions"),
                Set.of("username", "password"));
        String name = username(json);
        if (findByName(name) != null) throw new RequestFailure(409, "username_exists", "用户名已存在");
        String now = Instant.now().toString();
        var info = new AccountInfo(UUID.randomUUID(), name, setup || flag(json, "admin", false),
                flag(json, "enabled", true), json.has("note") ? textField(json, "note") : "",
                now, now, WebPermissions.parse(json.has("permissions")
                        ? jsonObject(json.get("permissions"), "permissions") : new JsonObject()));
        var next = new LinkedHashMap<>(accounts);
        next.put(info.id, withPassword(info, textField(json, "password")));
        persist(next);
        return info;
    }

    synchronized AccountInfo update(UUID id, JsonObject json) throws IOException {
        requireFieldsAny(json, Set.of("admin", "enabled", "note", "permissions", "password"), Set.of());
        var old = account(id);
        var before = old.info;
        var info = new AccountInfo(id, before.username, flag(json, "admin", before.admin),
                flag(json, "enabled", before.enabled),
                json.has("note") ? textField(json, "note") : before.note, before.createdAt,
                Instant.now().toString(), json.has("permissions")
                        ? WebPermissions.parse(jsonObject(json.get("permissions"), "permissions")) : before.permissions);
        if (info.admin == before.admin && info.enabled == before.enabled && info.note.equals(before.note)
                && info.permissions.equals(before.permissions) && (!json.has("password") || textField(json, "password").isEmpty())) {
            return before;
        }
        if (!info.admin || !info.enabled) protectLastAdmin(before);
        String password = json.has("password") ? textField(json, "password") : "";
        var next = new LinkedHashMap<>(accounts);
        next.put(id, password.isEmpty() ? new Account(info, old.salt, old.passwordHash) : withPassword(info, password));
        persist(next);
        if (!info.enabled || !password.isEmpty()) removeSessions(id);
        return info;
    }

    synchronized void delete(UUID id, User actor) throws IOException {
        protectLastAdmin(account(id).info);
        if (actor.id.equals(id)) throw new RequestFailure(409, "self_delete", "不能删除当前账号");
        var next = new LinkedHashMap<>(accounts);
        next.remove(id);
        persist(next);
        removeSessions(id);
    }

    private void protectLastAdmin(AccountInfo before) {
        if (before.enabled && before.admin && accounts.values().stream()
                .noneMatch(a -> !a.info.id.equals(before.id) && a.info.admin && a.info.enabled)) {
            throw new RequestFailure(409, "last_admin_protected", "必须保留一个已启用的管理员");
        }
    }

    private Account account(UUID id) {
        var result = accounts.get(id);
        if (result == null) throw new RequestFailure(404, "not_found", "账号不存在");
        return result;
    }

    private Account findByName(String name) {
        return accounts.values().stream().filter(a -> a.info.username.equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    private static String username(JsonObject json) {
        String name = string(json, "username");
        if (!name.matches("[A-Za-z0-9._-]{1,32}")) throw invalid("用户名格式错误");
        return name;
    }

    private static String textField(JsonObject json, String key) {
        String value = optionalString(json, key);
        if (value == null) throw invalid(key + " must be a string");
        return value;
    }

    private static boolean flag(JsonObject json, String key, boolean fallback) {
        return json.has(key) ? requiredBoolean(json, key) : fallback;
    }

    private static Account withPassword(AccountInfo info, String password) {
        if (password.length() < 6 || password.length() > 128) throw invalid("密码长度必须为 6 至 128 个字符");
        byte[] salt = random(16);
        return new Account(info, Base64.getEncoder().encodeToString(salt),
                Base64.getEncoder().encodeToString(derive(password, salt)));
    }

    private static byte[] random(int count) {
        byte[] bytes = new byte[count];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static byte[] derive(String password, byte[] salt) {
        var spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("无法使用 PBKDF2WithHmacSHA256", e);
        } finally {
            spec.clearPassword();
        }
    }
}
