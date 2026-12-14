package ssg.legoflow.acl.config;

import ssg.legoflow.acl.AclDomainBuilder;
import ssg.legoflow.acl.model.AclDomain;
import ssg.legoflow.acl.model.AclRule;

import java.io.*;
import java.nio.file.Path;
import java.util.*;

/**
 * Load ACL domain from JSON.
 *
 * <p>Schema (minimal dependencies — uses only JDK JSON parsing):
 * <pre>
 * {
 *   "domain": { "name": "Test", "keySize": 2048, "validityYears": 10, "withCerts": true },
 *   "roles": [ { "name": "admin", "permissions": ["*"] } ],
 *   "groups": [ { "name": "admins", "roles": ["admin"], "members": [] } ],
 *   "acls": [ { "name": "admin-all", "uri": "**", "control": "ALLOW", "accessLevel": "ALL", "roles": ["admin"] } ],
 *   "users": [ { "username": "admin", "password": "admin", "roles": ["admin"], "groups": ["admins"] } ]
 * }
 * </pre>
 */
public final class JsonAclLoader {
    private JsonAclLoader() {}

    public static AclDomain load(InputStream is) throws IOException {
        var json = new BufferedReader(new InputStreamReader(is)).lines().collect(java.util.stream.Collectors.joining("\n"));
        return parseJson(json);
    }

    public static AclDomain load(File file) throws IOException {
        try (var is = new FileInputStream(file)) { return load(is); }
    }

    public static AclDomain load(Path path) throws IOException {
        return load(path.toFile());
    }

    /**
     * Parse a JSON object into an AclDomain. Uses a simple manual parser to avoid
     * external deps; the object shape is the one documented above — a nested object
     * for the domain section and arrays of objects for roles/groups/acls/users.
     * Only the domain section is required; the other sections are optional.
     */
    static AclDomain parseJson(String json) {
        var obj = parseObject(json.trim());
        if (obj.get("domain") == null) throw new IllegalArgumentException("Missing required section: domain");
        var domainObj = (Map<?, ?>) obj.get("domain");
        var builder = new AclDomainBuilder();
        builder.name((String) domainObj.get("name"));
        for (var e : domainObj.entrySet()) {
            String k = (String) e.getKey();
            Object v = e.getValue();
            if ("keySize".equals(k)) builder.keySize(((Number) v).intValue());
            else if ("validityYears".equals(k)) builder.validityYears(((Number) v).longValue());
            else if ("withCerts".equals(k) && Boolean.TRUE.equals(v)) builder.withCerts();
        }

        // Roles
        var roles = (List<?>) obj.get("roles");
        if (roles != null) {
            for (var r : roles) {
                var rn = (Map<?, ?>) r;
                var perms = listToSet((List<?>) rn.get("permissions"));
                builder.role((String) rn.get("name"), perms.isEmpty() ? null : perms);
            }
        }

        // Groups
        var groups = (List<?>) obj.get("groups");
        if (groups != null) {
            for (var g : groups) {
                var gn = (Map<?, ?>) g;
                builder.group((String) gn.get("name"), listToSet((List<?>) gn.get("roles")),
                        listToSet((List<?>) gn.get("members")), null);
            }
        }

        // ACLs
        var acls = (List<?>) obj.get("acls");
        if (acls != null) {
            for (var a : acls) {
                var an = (Map<?, ?>) a;
                var controlVal = (String) an.get("control");
                var levelVal = (String) an.get("accessLevel");
                var control = AclRule.Control.valueOf(controlVal != null ? controlVal : "ALLOW");
                var level = AclRule.AccessLevel.valueOf(levelVal != null ? levelVal : "READ");
                var aRoles = listToSet((List<?>) an.get("roles"));
                if (aRoles.isEmpty())
                    builder.acl((String) an.get("name"), (String) an.get("uri"), (String) an.get("description"), control, level);
                else
                    builder.acl((String) an.get("name"), (String) an.get("uri"), (String) an.get("description"), control, level, aRoles);
            }
        }

        // Users
        var users = (List<?>) obj.get("users");
        if (users != null) {
            for (var u : users) {
                var un = (Map<?, ?>) u;
                builder.user((String) un.get("username"), (String) un.get("password"),
                        listToSet((List<?>) un.get("roles")), listToSet((List<?>) un.get("groups")), null);
            }
        }

        return builder.build();
    }

    private static List parseArray(String s) {
        var list = new ArrayList<Object>();
        var trimmed = s.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            var inner = trimmed.substring(1, trimmed.length() - 1).trim();
            if (!inner.isEmpty()) {
                for (var item : tokenize(inner)) {
                    list.add(parseValue(item));
                }
            }
        }
        return list;
    }

    private static Map<String, Object> parseObject(String s) {
        var map = new LinkedHashMap<String, Object>();
        var trimmed = s.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            var inner = trimmed.substring(1, trimmed.length() - 1).trim();
            if (!inner.isEmpty()) {
                for (var item : tokenize(inner)) {
                    var colon = item.indexOf(':');
                    if (colon > 0) {
                        String key = item.substring(0, colon).trim().replaceAll("^\"|\"$", "");
                        String value = item.substring(colon + 1).trim();
                        map.put(key, parseValue(value));
                    }
                }
            }
        }
        return map;
    }

    private static Object parseValue(String s) {
        s = s.trim();
        if (s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
        if (s.equals("true")) return true;
        if (s.equals("false")) return false;
        if (s.startsWith("[") || s.startsWith("{")) {
            if (s.startsWith("[")) return parseArray(s);
            return parseObject(s);
        }
        try { return Long.parseLong(s); } catch (NumberFormatException e) {
            try { return Integer.parseInt(s); } catch (NumberFormatException e2) {
                return s;
            }
        }
    }

    /**
     * Split on top-level commas. String contents are tracked so a comma, bracket or
     * brace inside a "quoted" value never splits the token or moves the depth.
     */
    private static List<String> tokenize(String s) {
        var tokens = new ArrayList<String>();
        int depth = 0;
        boolean inString = false;
        var current = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                current.append(c);
                if (c == '\\' && i + 1 < s.length()) {
                    current.append(s.charAt(++i));
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
                current.append(c);
            } else if (c == '[' || c == '{') { depth++; current.append(c); }
            else if (c == ']' || c == '}') { depth--; current.append(c); }
            else if (c == ',' && depth == 0) {
                tokens.add(current.toString());
                current = new StringBuilder();
            } else { current.append(c); }
        }
        if (!current.isEmpty()) tokens.add(current.toString());
        return tokens;
    }

    private static Set<String> listToSet(List<?> list) {
        if (list == null) return Set.of();
        return list.stream().map(Object::toString).collect(java.util.stream.Collectors.toSet());
    }
}
