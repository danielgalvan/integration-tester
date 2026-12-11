import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** Local-only Oracle procedure runner. Request values are always JDBC binds. */
public final class OpsProcedureRunner {
    private static final int MAX_REQUEST_BYTES = 12 * 1024 * 1024;
    private static final int TEST_TTL_SECONDS = 600;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z][A-Za-z0-9_$#]{0,127}");
    private static final Pattern DECIMAL_NUMBER = Pattern.compile("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)");

    private final HttpServer server;
    private final Map<String, Profile> profiles;
    private final String activeConfigProfile;
    private final Path webRoot;
    private final String requestToken = UUID.randomUUID().toString();
    private final Map<String, Instant> successfulTests = new ConcurrentHashMap<>();

    private OpsProcedureRunner(int port, Path configPath, Path webRoot) throws IOException {
        LoadedConfig loadedConfig = loadProfiles(configPath);
        this.profiles = loadedConfig.profiles;
        this.activeConfigProfile = loadedConfig.profile;
        this.webRoot = webRoot;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.server.setExecutor(Executors.newFixedThreadPool(8));
        this.server.createContext("/", this::handle);
    }

    public static void main(String[] args) throws Exception {
        int port = 8765;
        Path config = Path.of(".env.ops.local");
        Path web = Path.of("web");
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--config" -> config = Path.of(args[++i]);
                case "--web" -> web = Path.of(args[++i]);
                case "--help", "-h" -> {
                    System.out.println("Usage: OpsProcedureRunner [--port 8765] [--config .env.ops.local] [--web web]");
                    return;
                }
                default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
            }
        }

        OpsProcedureRunner runner = new OpsProcedureRunner(port, config, web);
        runner.server.start();
        System.out.println("Runner listening at http://127.0.0.1:" + port + "/ (local only)");
    }

    private void handle(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        String path = exchange.getRequestURI().getPath();
        try {
            if ("/".equals(path) || "/index.html".equals(path)) {
                serveIndex(exchange);
                return;
            }
            if (!path.startsWith("/api/")) {
                sendJson(exchange, 404, Map.of("error", "Not found"));
                return;
            }
            if (!requestToken.equals(exchange.getRequestHeaders().getFirst("X-Runner-Token"))) {
                sendJson(exchange, 403, Map.of("error", "Invalid local runner token"));
                return;
            }
            if ("GET".equals(exchange.getRequestMethod()) && "/api/connections".equals(path)) {
                handleConnections(exchange);
            } else if ("POST".equals(exchange.getRequestMethod()) && "/api/test".equals(path)) {
                handleTest(exchange);
            } else if ("POST".equals(exchange.getRequestMethod()) && "/api/parameters".equals(path)) {
                handleParameters(exchange);
            } else if ("POST".equals(exchange.getRequestMethod()) && "/api/execute".equals(path)) {
                handleExecute(exchange);
            } else {
                sendJson(exchange, 404, Map.of("error", "Not found"));
            }
        } catch (BadRequest error) {
            sendJson(exchange, 400, Map.of("error", error.getMessage()));
        } catch (SQLException error) {
            sendJson(exchange, 502, oracleError(error));
        } catch (Exception error) {
            sendJson(exchange, 500, Map.of("error", safeMessage(error)));
        } finally {
            exchange.close();
        }
    }

    private void serveIndex(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        Path root = webRoot.toAbsolutePath().normalize();
        Path index = root.resolve("index.html").normalize();
        if (!index.startsWith(root)) {
            sendJson(exchange, 404, Map.of("error", "Not found"));
            return;
        }
        if (!Files.isRegularFile(index)) {
            sendText(exchange, 500, "Runner UI file is missing: " + index, "text/plain; charset=utf-8");
            return;
        }
        String html = Files.readString(index, StandardCharsets.UTF_8).replace("__RUNNER_TOKEN__", requestToken);
        sendText(exchange, 200, html, "text/html; charset=utf-8");
    }

    private void handleConnections(HttpExchange exchange) throws IOException {
        List<Map<String, Object>> connections = new ArrayList<>();
        for (String name : List.of("OPSProjetos", "OPS")) {
            Profile profile = profiles.get(name);
            connections.add(Map.of("name", name, "configured", profile != null));
        }
        sendJson(exchange, 200, Map.of("connections", connections, "profile", activeConfigProfile));
    }

    private void handleTest(HttpExchange exchange) throws IOException, SQLException {
        Map<String, String> form = readForm(exchange);
        String name = required(form, "connection");
        Profile profile = requireProfile(name);
        long started = System.nanoTime();
        Map<String, Object> result = new LinkedHashMap<>();
        try (Connection connection = open(profile)) {
            connection.setAutoCommit(false);
            setReadOnly(connection);
            try (Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery(
                         "SELECT SYS_CONTEXT('USERENV','DB_NAME'), SYS_CONTEXT('USERENV','SERVICE_NAME'), "
                                 + "SYS_CONTEXT('USERENV','SESSION_USER'), SYS_CONTEXT('USERENV','CURRENT_SCHEMA') FROM DUAL")) {
                if (!row.next()) throw new SQLException("Connection probe returned no row.");
                result.put("ok", true);
                result.put("connection", name);
                result.put("database", row.getString(1));
                result.put("service", row.getString(2));
                result.put("sessionUser", row.getString(3));
                result.put("schema", row.getString(4));
                result.put("configProfile", activeConfigProfile);
            }
            connection.rollback();
        }
        result.put("elapsedMs", elapsedMs(started));
        successfulTests.put(name, Instant.now());
        sendJson(exchange, 200, result);
    }

    private void handleParameters(HttpExchange exchange) throws IOException, SQLException {
        Map<String, String> form = readForm(exchange);
        String connectionName = required(form, "connection");
        requireRecentTest(connectionName);
        ProcedureRef ref = ProcedureRef.parse(required(form, "procedure"));
        Profile profile = requireProfile(connectionName);

        List<Signature> signatures;
        try (Connection connection = open(profile)) {
            connection.setAutoCommit(false);
            setReadOnly(connection);
            signatures = findSignatures(connection, ref);
            connection.rollback();
        }
        if (signatures.isEmpty()) {
            throw new BadRequest("No visible signature found in ALL_ARGUMENTS for " + ref.displayInput + ".");
        }
        List<Map<String, Object>> output = signatures.stream().map(Signature::asMap).toList();
        sendJson(exchange, 200, Map.of("connection", connectionName, "procedure", ref.displayInput,
                "signatures", output));
    }

    private void handleExecute(HttpExchange exchange) throws IOException, SQLException {
        Map<String, String> form = readForm(exchange);
        String connectionName = required(form, "connection");
        ProcedureRef ref = ProcedureRef.parse(required(form, "procedure"));
        String signatureId = required(form, "signatureId");
        boolean rollbackAfter = parseRollback(form);
        validateCommitConfirmation(form, rollbackAfter);
        requireRecentTest(connectionName);
        Profile profile = requireProfile(connectionName);
        long started = System.nanoTime();
        List<String> outputClobs = new ArrayList<>();
        Connection connection = null;
        List<Clob> temporaryClobs = new ArrayList<>();
        try {
            connection = open(profile);
            connection.setAutoCommit(false);
            List<Signature> signatures = findSignatures(connection, ref);
            Signature signature = signatures.stream().filter(item -> item.id.equals(signatureId)).findFirst()
                    .orElseThrow(() -> new BadRequest("Signature is stale. Reload parameters before execution."));
            if (!signature.supported) throw new BadRequest(signature.unsupportedReason);
            validateNumberArguments(signature, form);

            String block = callBlock(signature);
            try (CallableStatement call = connection.prepareCall(block)) {
                bindArguments(call, signature, form, temporaryClobs);
                call.execute();
                for (int i = 0; i < signature.arguments.size(); i++) {
                    Argument argument = signature.arguments.get(i);
                    if ("OUT".equals(argument.direction) && "CLOB".equals(argument.dataType)) {
                        Clob clob = call.getClob(i + 1);
                        outputClobs.add(readClob(clob));
                        if (clob != null) clob.free();
                    }
                }
            }

            if (rollbackAfter) connection.rollback(); else connection.commit();
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("status", "SUCCESS");
            response.put("connection", connectionName);
            response.put("routine", signature.routineDisplay());
            response.put("rollbackSelected", rollbackAfter);
            response.put("elapsedMs", elapsedMs(started));
            response.put("outClobs", outputClobs);
            sendJson(exchange, 200, response);
        } catch (SQLException error) {
            if (connection != null) {
                try { connection.rollback(); } catch (SQLException ignored) { }
            }
            Map<String, Object> response = oracleError(error);
            response.put("ok", false);
            response.put("status", "ERROR");
            response.put("connection", connectionName);
            response.put("routine", ref.displayInput);
            response.put("elapsedMs", elapsedMs(started));
            sendJson(exchange, 502, response);
        } finally {
            for (Clob clob : temporaryClobs) {
                try { clob.free(); } catch (SQLException ignored) { }
            }
            if (connection != null) {
                try { connection.close(); } catch (SQLException ignored) { }
            }
        }
    }

    private static void bindArguments(CallableStatement call, Signature signature, Map<String, String> form,
                                      List<Clob> temporaryClobs) throws SQLException {
        for (int i = 0; i < signature.arguments.size(); i++) {
            Argument argument = signature.arguments.get(i);
            int bind = i + 1;
            if ("OUT".equals(argument.direction) && "CLOB".equals(argument.dataType)) {
                call.registerOutParameter(bind, Types.CLOB);
            } else if ("IN".equals(argument.direction) && "CLOB".equals(argument.dataType)) {
                String rawJson = required(form, "arg_" + argument.position);
                if (!JsonValueValidator.isObjectOrArray(rawJson)) {
                    throw new BadRequest(argument.name + " must contain a valid JSON object or array.");
                }
                Clob clob = call.getConnection().createClob();
                clob.setString(1, rawJson);
                temporaryClobs.add(clob);
                call.setClob(bind, clob);
            } else if ("IN".equals(argument.direction) && "VARCHAR2".equals(argument.dataType)) {
                String value = required(form, "arg_" + argument.position);
                call.setString(bind, value);
            } else if ("IN".equals(argument.direction) && "NUMBER".equals(argument.dataType)) {
                String value = required(form, "arg_" + argument.position);
                String parameterName = argument.name.isBlank() ? "ARG_" + argument.position : argument.name;
                call.setBigDecimal(bind, parseNumberArgument(parameterName, value));
            } else {
                throw new BadRequest("Unsupported argument " + argument.name + " (" + argument.direction
                        + " " + argument.dataType + "). Supported types: IN CLOB, IN VARCHAR2, IN NUMBER, OUT CLOB.");
            }
        }
    }

    static BigDecimal parseNumberArgument(String parameterName, String rawValue) {
        String value = rawValue == null ? "" : rawValue.strip();
        if (!DECIMAL_NUMBER.matcher(value).matches()) {
            throw new BadRequest("Invalid number for parameter " + parameterName
                    + ". Use an optional sign and a point as the decimal separator.");
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException error) {
            throw new BadRequest("Invalid number for parameter " + parameterName
                    + ". Use an optional sign and a point as the decimal separator.");
        }
    }

    private static void validateNumberArguments(Signature signature, Map<String, String> form) {
        for (Argument argument : signature.arguments) {
            if ("IN".equals(argument.direction) && "NUMBER".equals(argument.dataType)) {
                String parameterName = argument.name.isBlank() ? "ARG_" + argument.position : argument.name;
                parseNumberArgument(parameterName, required(form, "arg_" + argument.position));
            }
        }
    }

    static boolean parseRollback(Map<String, String> form) {
        if (!form.containsKey("rollback")) return true;
        String value = form.get("rollback");
        if ("true".equals(value)) return true;
        if ("false".equals(value)) return false;
        throw new BadRequest("Field 'rollback' must be exactly 'true' or 'false'.");
    }

    static void validateCommitConfirmation(Map<String, String> form, boolean rollbackAfter) {
        if (!rollbackAfter && !"true".equals(form.get("commitConfirmed"))) {
            throw new BadRequest("Explicit confirmation is required when rollback is disabled.");
        }
    }

    private static String callBlock(Signature signature) {
        String routine = sqlIdentifier(signature.owner) + ".";
        if (signature.packageName != null && !signature.packageName.isBlank()) {
            routine += sqlIdentifier(signature.packageName) + ".";
        }
        routine += sqlIdentifier(signature.objectName);
        if (signature.arguments.isEmpty()) return "BEGIN " + routine + "; END;";
        String markers = String.join(",", java.util.Collections.nCopies(signature.arguments.size(), "?"));
        return "BEGIN " + routine + "(" + markers + "); END;";
    }

    private static List<Signature> findSignatures(Connection connection, ProcedureRef ref) throws SQLException {
        List<Signature> found;
        if (ref.owner != null && ref.packageName != null) {
            found = queryArguments(connection, ref.owner, ref.packageName, ref.objectName);
        } else if (ref.packageName != null) {
            found = queryArguments(connection, null, ref.packageName, ref.objectName);
            if (found.isEmpty()) found = queryArguments(connection, ref.packageName, null, ref.objectName);
        } else {
            found = queryArguments(connection, null, null, ref.objectName);
        }
        return found.stream().sorted(Comparator.comparing((Signature s) -> s.owner)
                .thenComparing(s -> s.packageName == null ? "" : s.packageName)
                .thenComparingInt(s -> s.subprogramId)).toList();
    }

    private static List<Signature> queryArguments(Connection connection, String owner, String packageName,
                                                  String objectName) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT OWNER, PACKAGE_NAME, OBJECT_NAME, OVERLOAD, SUBPROGRAM_ID, "
                + "ARGUMENT_NAME, POSITION, SEQUENCE, IN_OUT, DATA_TYPE, DATA_LENGTH, DATA_PRECISION, DATA_SCALE, "
                + "DEFAULTED, TYPE_OWNER, TYPE_NAME, DATA_LEVEL FROM ALL_ARGUMENTS "
                + "WHERE UPPER(OBJECT_NAME)=? AND DATA_LEVEL=0");
        if (owner != null) sql.append(" AND UPPER(OWNER)=?");
        if (packageName != null) sql.append(" AND UPPER(PACKAGE_NAME)=?");
        if (packageName == null && owner != null) sql.append(" AND PACKAGE_NAME IS NULL");
        sql.append(" ORDER BY OWNER, PACKAGE_NAME, OBJECT_NAME, SUBPROGRAM_ID, POSITION");

        Map<String, SignatureBuilder> groups = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            int index = 1;
            statement.setString(index++, objectName.toUpperCase(Locale.ROOT));
            if (owner != null) statement.setString(index++, owner.toUpperCase(Locale.ROOT));
            if (packageName != null) statement.setString(index, packageName.toUpperCase(Locale.ROOT));
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String actualOwner = rows.getString("OWNER");
                    String actualPackage = rows.getString("PACKAGE_NAME");
                    String actualObject = rows.getString("OBJECT_NAME");
                    int subprogramId = rows.getInt("SUBPROGRAM_ID");
                    String overload = rows.getString("OVERLOAD");
                    String key = actualOwner + "|" + nullToEmpty(actualPackage) + "|" + actualObject + "|" + subprogramId;
                    SignatureBuilder builder = groups.computeIfAbsent(key, ignored ->
                            new SignatureBuilder(actualOwner, actualPackage, actualObject, overload, subprogramId));
                    int position = rows.getInt("POSITION");
                    if (position == 0) {
                        builder.functionReturn = true;
                        continue;
                    }
                    builder.arguments.add(new Argument(
                            nullToEmpty(rows.getString("ARGUMENT_NAME")),
                            position,
                            rows.getInt("SEQUENCE"),
                            nullToEmpty(rows.getString("IN_OUT")),
                            nullToEmpty(rows.getString("DATA_TYPE")),
                            rows.getInt("DATA_LENGTH"),
                            nullableInteger(rows, "DATA_PRECISION"),
                            nullableInteger(rows, "DATA_SCALE"),
                            "Y".equalsIgnoreCase(rows.getString("DEFAULTED")),
                            nullToEmpty(rows.getString("TYPE_OWNER")),
                            nullToEmpty(rows.getString("TYPE_NAME"))));
                }
            }
        }
        List<Signature> result = new ArrayList<>();
        for (SignatureBuilder group : groups.values()) {
            group.arguments.sort(Comparator.comparingInt(argument -> argument.position));
            result.add(group.build());
        }
        return result;
    }

    private static Integer nullableInteger(ResultSet rows, String column) throws SQLException {
        int value = rows.getInt(column);
        return rows.wasNull() ? null : value;
    }

    private static Map<String, Object> oracleError(SQLException error) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("oracleCode", error.getErrorCode());
        result.put("sqlState", error.getSQLState());
        result.put("oracleError", safeMessage(error));
        return result;
    }

    private void requireRecentTest(String connectionName) {
        requireProfile(connectionName);
        Instant lastTest = successfulTests.get(connectionName);
        if (lastTest == null || lastTest.plusSeconds(TEST_TTL_SECONDS).isBefore(Instant.now())) {
            throw new BadRequest("Test the selected connection before loading parameters or executing.");
        }
    }

    private Profile requireProfile(String name) {
        Profile profile = profiles.get(name);
        if (profile == null) throw new BadRequest("Connection is not configured: " + name);
        return profile;
    }

    private static Connection open(Profile profile) throws SQLException {
        Properties credentials = new Properties();
        credentials.setProperty("user", profile.user);
        credentials.setProperty("password", profile.password);
        credentials.setProperty("oracle.net.CONNECT_TIMEOUT", "8000");
        credentials.setProperty("oracle.jdbc.ReadTimeout", "30000");
        String url = "jdbc:oracle:thin:@//" + profile.host + ":" + profile.port + "/" + profile.service;
        return DriverManager.getConnection(url, credentials);
    }

    private static void setReadOnly(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET TRANSACTION READ ONLY");
        }
    }

    private static LoadedConfig loadProfiles(Path configPath) throws IOException {
        Path resolved = configPath.isAbsolute() ? configPath : Path.of(System.getProperty("user.dir")).resolve(configPath);
        Properties local = new Properties();
        if (Files.isRegularFile(resolved)) {
            try (Reader reader = Files.newBufferedReader(resolved, StandardCharsets.UTF_8)) {
                local.load(reader);
            }
        }
        String profile = value(local, "APP_CONFIG_PROFILE");
        if (profile == null || profile.isBlank()) profile = "development";
        profile = profile.toLowerCase(Locale.ROOT);
        List<String> permitted = switch (profile) {
            case "development" -> List.of("OPSProjetos", "OPS");
            case "homologation" -> List.of("OPSProjetos");
            case "production" -> List.of("OPS");
            default -> throw new IOException("Unsupported APP_CONFIG_PROFILE in Oracle configuration.");
        };
        Map<String, Profile> result = new LinkedHashMap<>();
        if (permitted.contains("OPSProjetos")) {
            addProfile(result, local, "OPSProjetos", new String[]{"OPSPROJETOS_DB_", "ORACLE_OPS_PROJETOS_"});
        }
        if (permitted.contains("OPS")) {
            addProfile(result, local, "OPS", new String[]{"OPS_DB_", "ORACLE_OPS_"});
        }
        return new LoadedConfig(result, profile);
    }

    private static void addProfile(Map<String, Profile> result, Properties local, String name, String[] prefixes) {
        String host = profileValue(local, prefixes, "HOST");
        String port = profileValue(local, prefixes, "PORT");
        String service = profileValue(local, prefixes, "SERVICE");
        String user = profileValue(local, prefixes, "USER");
        String password = profileValue(local, prefixes, "PASSWORD");
        if (nonBlank(host) && nonBlank(port) && nonBlank(service) && nonBlank(user) && nonBlank(password)) {
            result.put(name, new Profile(name, host, port, service, user, password));
        }
    }

    private static String profileValue(Properties local, String[] prefixes, String suffix) {
        for (String prefix : prefixes) {
            String result = value(local, prefix + suffix);
            if (nonBlank(result)) return result;
        }
        return null;
    }

    private static String value(Properties local, String key) {
        String fromEnvironment = System.getenv(key);
        if (fromEnvironment != null && !fromEnvironment.isBlank()) return fromEnvironment;
        return local.getProperty(key);
    }

    private static boolean nonBlank(String value) { return value != null && !value.isBlank(); }

    private static Map<String, String> readForm(HttpExchange exchange) throws IOException {
        byte[] bytes = readLimited(exchange.getRequestBody(), MAX_REQUEST_BYTES);
        String body = new String(bytes, StandardCharsets.UTF_8);
        Map<String, String> values = new LinkedHashMap<>();
        if (body.isBlank()) return values;
        for (String part : body.split("&")) {
            int separator = part.indexOf('=');
            String key = separator < 0 ? part : part.substring(0, separator);
            String value = separator < 0 ? "" : part.substring(separator + 1);
            values.put(URLDecoder.decode(key, StandardCharsets.UTF_8), URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return values;
    }

    private static byte[] readLimited(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) >= 0) {
            total += count;
            if (total > limit) throw new IOException("Request body is too large.");
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }

    private static String required(Map<String, String> form, String name) {
        String value = form.get(name);
        if (value == null) throw new BadRequest("Missing field: " + name);
        return value;
    }

    private static String validateIdentifier(String name) {
        if (!IDENTIFIER.matcher(name).matches()) throw new BadRequest("Invalid Oracle identifier: " + name);
        return name.toUpperCase(Locale.ROOT);
    }

    private static String sqlIdentifier(String name) {
        if (!IDENTIFIER.matcher(name).matches()) throw new BadRequest("Unsafe identifier returned by ALL_ARGUMENTS.");
        return name.toUpperCase(Locale.ROOT);
    }

    private static String readClob(Clob clob) throws SQLException, IOException {
        if (clob == null) return "";
        StringBuilder content = new StringBuilder();
        try (Reader reader = clob.getCharacterStream()) {
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) >= 0) content.append(buffer, 0, count);
        }
        return content.toString();
    }

    private static long elapsedMs(long started) { return (System.nanoTime() - started) / 1_000_000L; }

    private static String nullToEmpty(String value) { return value == null ? "" : value; }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null ? error.getClass().getSimpleName() : message;
    }

    private static void sendJson(HttpExchange exchange, int status, Object value) throws IOException {
        sendText(exchange, status, Json.encode(value), "application/json; charset=utf-8");
    }

    private static void sendText(HttpExchange exchange, int status, String value, String contentType) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) { output.write(bytes); }
    }

    private record Profile(String name, String host, String port, String service, String user, String password) { }
    private record LoadedConfig(Map<String, Profile> profiles, String profile) { }

    private record ProcedureRef(String displayInput, String owner, String packageName, String objectName) {
        static ProcedureRef parse(String input) {
            String[] parts = input.trim().split("\\.", -1);
            if (parts.length < 1 || parts.length > 3) throw new BadRequest("Use PROCEDURE, PACKAGE.PROCEDURE, or OWNER.PACKAGE.PROCEDURE.");
            for (int i = 0; i < parts.length; i++) parts[i] = validateIdentifier(parts[i]);
            return switch (parts.length) {
                case 1 -> new ProcedureRef(parts[0], null, null, parts[0]);
                case 2 -> new ProcedureRef(String.join(".", parts), null, parts[0], parts[1]);
                case 3 -> new ProcedureRef(String.join(".", parts), parts[0], parts[1], parts[2]);
                default -> throw new BadRequest("Invalid procedure name.");
            };
        }
    }

    private record Argument(String name, int position, int sequence, String direction, String dataType,
                            int dataLength, Integer precision, Integer scale, boolean defaulted,
                            String typeOwner, String typeName) {
        Map<String, Object> asMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("name", name.isBlank() ? "ARG_" + position : name);
            result.put("position", position);
            result.put("sequence", sequence);
            result.put("direction", direction);
            result.put("dataType", dataType);
            result.put("dataLength", dataLength);
            result.put("precision", precision);
            result.put("scale", scale);
            result.put("defaulted", defaulted);
            result.put("typeOwner", typeOwner);
            result.put("typeName", typeName);
            result.put("supported", supported());
            return result;
        }

        boolean supported() {
            return ("IN".equals(direction) && ("CLOB".equals(dataType) || "VARCHAR2".equals(dataType)
                    || "NUMBER".equals(dataType)))
                    || ("OUT".equals(direction) && "CLOB".equals(dataType));
        }
    }

    private static final class SignatureBuilder {
        final String owner;
        final String packageName;
        final String objectName;
        final String overload;
        final int subprogramId;
        final List<Argument> arguments = new ArrayList<>();
        boolean functionReturn;

        SignatureBuilder(String owner, String packageName, String objectName, String overload, int subprogramId) {
            this.owner = owner;
            this.packageName = packageName;
            this.objectName = objectName;
            this.overload = overload;
            this.subprogramId = subprogramId;
        }

        Signature build() { return new Signature(owner, packageName, objectName, overload, subprogramId, arguments, functionReturn); }
    }

    private static final class Signature {
        final String owner;
        final String packageName;
        final String objectName;
        final String overload;
        final int subprogramId;
        final List<Argument> arguments;
        final boolean functionReturn;
        final boolean supported;
        final String unsupportedReason;
        final String id;

        Signature(String owner, String packageName, String objectName, String overload, int subprogramId,
                  List<Argument> arguments, boolean functionReturn) {
            this.owner = owner;
            this.packageName = packageName;
            this.objectName = objectName;
            this.overload = overload;
            this.subprogramId = subprogramId;
            this.arguments = List.copyOf(arguments);
            this.functionReturn = functionReturn;
            this.id = owner + "|" + nullToEmpty(packageName) + "|" + objectName + "|" + subprogramId;
            String unsupported = null;
            if (functionReturn) unsupported = "This routine is a function; only procedures are supported.";
            for (Argument argument : arguments) {
                if (!argument.supported()) {
                    unsupported = "Unsupported argument " + argument.name + " (" + argument.direction + " "
                            + argument.dataType + "). Supported types: IN CLOB, IN VARCHAR2, IN NUMBER, OUT CLOB.";
                    break;
                }
            }
            this.supported = unsupported == null;
            this.unsupportedReason = unsupported;
        }

        String routineDisplay() {
            return owner + "." + (packageName == null || packageName.isBlank() ? "" : packageName + ".")
                    + objectName + (overload == null || overload.isBlank() ? "" : " [overload " + overload + "]");
        }

        String signatureDisplay() {
            String parameters = arguments.stream().map(argument ->
                    argument.position + ":" + (argument.name.isBlank() ? "ARG_" + argument.position : argument.name)
                            + " " + argument.direction + " " + argument.dataType).reduce((a, b) -> a + ", " + b).orElse("");
            return routineDisplay() + "(" + parameters + ")";
        }

        Map<String, Object> asMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            result.put("owner", owner);
            result.put("packageName", packageName);
            result.put("objectName", objectName);
            result.put("overload", overload);
            result.put("subprogramId", subprogramId);
            result.put("signature", signatureDisplay());
            result.put("supported", supported);
            result.put("unsupportedReason", unsupportedReason);
            result.put("arguments", arguments.stream().map(Argument::asMap).toList());
            return result;
        }
    }

    private static final class BadRequest extends RuntimeException {
        BadRequest(String message) { super(message); }
    }

    private static final class JsonValueValidator {
        private final String text;
        private int index;

        private JsonValueValidator(String text) { this.text = text; }

        static boolean isObjectOrArray(String text) {
            try {
                JsonValueValidator parser = new JsonValueValidator(text);
                parser.skipWhitespace();
                if (parser.index >= text.length()) return false;
                char first = text.charAt(parser.index);
                if (first != '{' && first != '[') return false;
                parser.parseValue();
                parser.skipWhitespace();
                return parser.index == text.length();
            } catch (IllegalArgumentException error) {
                return false;
            }
        }

        private void parseValue() {
            skipWhitespace();
            if (index >= text.length()) throw invalid();
            char current = text.charAt(index);
            if (current == '{') parseObject();
            else if (current == '[') parseArray();
            else if (current == '"') parseString();
            else if (current == 't') parseLiteral("true");
            else if (current == 'f') parseLiteral("false");
            else if (current == 'n') parseLiteral("null");
            else parseNumber();
        }

        private void parseObject() {
            expect('{'); skipWhitespace();
            if (take('}')) return;
            while (true) {
                skipWhitespace(); parseString(); skipWhitespace(); expect(':'); parseValue(); skipWhitespace();
                if (take('}')) return;
                expect(',');
            }
        }

        private void parseArray() {
            expect('['); skipWhitespace();
            if (take(']')) return;
            while (true) {
                parseValue(); skipWhitespace();
                if (take(']')) return;
                expect(',');
            }
        }

        private void parseString() {
            expect('"');
            while (index < text.length()) {
                char current = text.charAt(index++);
                if (current == '"') return;
                if (current < 0x20) throw invalid();
                if (current == '\\') {
                    if (index >= text.length()) throw invalid();
                    char escape = text.charAt(index++);
                    if (escape == 'u') {
                        for (int i = 0; i < 4; i++) {
                            if (index >= text.length() || Character.digit(text.charAt(index++), 16) < 0) throw invalid();
                        }
                    } else if ("\"\\/bfnrt".indexOf(escape) < 0) throw invalid();
                }
            }
            throw invalid();
        }

        private void parseNumber() {
            int start = index;
            take('-');
            if (take('0')) { if (index < text.length() && Character.isDigit(text.charAt(index))) throw invalid(); }
            else { requireDigits(); }
            if (take('.')) requireDigits();
            if (take('e') || take('E')) { if (!take('+')) take('-'); requireDigits(); }
            if (start == index) throw invalid();
        }

        private void parseLiteral(String literal) {
            if (!text.startsWith(literal, index)) throw invalid();
            index += literal.length();
        }

        private void requireDigits() {
            int start = index;
            while (index < text.length() && Character.isDigit(text.charAt(index))) index++;
            if (start == index) throw invalid();
        }

        private void skipWhitespace() {
            while (index < text.length() && " \t\r\n".indexOf(text.charAt(index)) >= 0) index++;
        }

        private boolean take(char expected) {
            if (index < text.length() && text.charAt(index) == expected) { index++; return true; }
            return false;
        }

        private void expect(char expected) { if (!take(expected)) throw invalid(); }
        private IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid JSON"); }
    }

    private static final class Json {
        static String encode(Object value) {
            if (value == null) return "null";
            if (value instanceof String text) return quote(text);
            if (value instanceof Number || value instanceof Boolean) return value.toString();
            if (value instanceof Map<?, ?> map) {
                List<String> entries = new ArrayList<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) entries.add(quote(String.valueOf(entry.getKey())) + ":" + encode(entry.getValue()));
                return "{" + String.join(",", entries) + "}";
            }
            if (value instanceof Collection<?> collection) {
                List<String> items = new ArrayList<>();
                for (Object item : collection) items.add(encode(item));
                return "[" + String.join(",", items) + "]";
            }
            return quote(String.valueOf(value));
        }

        private static String quote(String text) {
            StringBuilder output = new StringBuilder("\"");
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"' -> output.append("\\\"");
                    case '\\' -> output.append("\\\\");
                    case '\b' -> output.append("\\b");
                    case '\f' -> output.append("\\f");
                    case '\n' -> output.append("\\n");
                    case '\r' -> output.append("\\r");
                    case '\t' -> output.append("\\t");
                    default -> { if (c < 0x20) output.append(String.format("\\u%04x", (int)c)); else output.append(c); }
                }
            }
            return output.append('"').toString();
        }
    }
}
