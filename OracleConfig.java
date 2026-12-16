import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

final class OracleConfig {
    final String profile;
    final Map<String, Target> targets = new LinkedHashMap<>();

    static Path path() {
        String file = System.getenv("ORACLE_CONFIG_FILE");
        return Path.of(file == null || file.isBlank() ? ".env.local" : file);
    }

    OracleConfig(Path file) throws IOException {
        Properties settings = read(file);
        String credentials = settings.getProperty("CREDENTIALS_FILE", "").strip();
        Properties db = credentials.isEmpty() ? settings : read(file.resolveSibling(credentials));
        profile = required(settings, "APP_CONFIG_PROFILE").toLowerCase(Locale.ROOT);
        String names = required(settings, "CONNECTIONS_" + profile.toUpperCase(Locale.ROOT));
        for (String entry : names.split(",", -1)) {
            String name = entry.strip();
            if (!name.matches("[A-Za-z][A-Za-z0-9_]*"))
                throw new IOException("Invalid connection alias");
            String prefix = key(name) + "_DB_";
            for (String existing : targets.keySet()) {
                if (key(existing).equals(key(name))) throw new IOException("Duplicate alias: " + name);
            }
            targets.put(name, new Target(name, required(db, prefix + "HOST"),
                    required(db, prefix + "PORT"), required(db, prefix + "SERVICE"),
                    required(db, prefix + "USER"), required(db, prefix + "PASSWORD")));
        }
    }

    Target select(String requested) {
        for (Target target : targets.values()) {
            if (requested == null || key(requested).equals(key(target.name()))) return target;
        }
        throw new IllegalArgumentException("Connection unavailable in active profile");
    }

    private static String key(String name) {
        return name.replace("_", "").toUpperCase(Locale.ROOT);
    }

    private static Properties read(Path file) throws IOException {
        Properties values = new Properties();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            values.load(reader);
        }
        return values;
    }

    private static String required(Properties values, String key) throws IOException {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) value = values.getProperty(key);
        if (value == null || value.isBlank()) throw new IOException("Missing setting: " + key);
        return value;
    }

    record Target(String name, String host, String port, String service, String user, String password) {
        @Override public String toString() { return name; }
    }
}
