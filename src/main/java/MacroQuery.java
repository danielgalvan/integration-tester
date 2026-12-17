import java.math.BigDecimal;
import java.sql.*;
import java.util.*;

final class MacroQuery {
    // Oracle 19c does not expose SQL_MACRO in ALL_PROCEDURES.
    private static final String MACROS = """
        SELECT o.owner, o.object_name AS item
          FROM all_objects o
         WHERE o.object_type = 'FUNCTION' AND o.status = 'VALID'
           AND EXISTS (
               SELECT 1 FROM all_source s
                WHERE s.owner = o.owner AND s.name = o.object_name AND s.type = 'FUNCTION'
                  AND REGEXP_LIKE(s.text, '(^|[[:space:]])SQL_MACRO([[:space:]]|[(]|$)', 'i')
                  AND NOT REGEXP_LIKE(s.text, 'SQL_MACRO[[:space:]]*[(][[:space:]]*SCALAR', 'i')
           )
        """;
    static final String CATALOG = MACROS + " AND INSTR(o.object_name, ?) > 0";

    static Map<String,Object> run(Connection db, String input, Map<String,String> form, boolean query)
            throws SQLException {
        String[] parts = input.strip().toUpperCase(Locale.ROOT).split("\\.", -1);
        if (parts.length > 2) throw new IllegalArgumentException("Informe MACRO ou SCHEMA.MACRO.");
        String name = parts[parts.length - 1];
        String owner = parts.length == 2 ? parts[0] : db.getSchema();
        String target = ViewQuery.identifier(owner) + "." + ViewQuery.identifier(name);
        var args = new LinkedHashMap<String,String>();
        String sql = """
            SELECT a.position, a.argument_name, a.data_type, a.in_out
              FROM all_arguments a
             WHERE a.owner = ? AND a.object_name = ? AND a.package_name IS NULL
               AND a.data_level = 0
               AND EXISTS (%s AND o.owner = a.owner AND o.object_name = a.object_name)
             ORDER BY a.position
            """.formatted(MACROS);
        boolean found = false;
        try (var stmt = db.prepareStatement(sql)) {
            stmt.setQueryTimeout(15);
            stmt.setString(1, owner);
            stmt.setString(2, name);
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString(3);
                    if (rs.getInt(1) == 0) {
                        found = Set.of("VARCHAR2", "CHAR", "CLOB").contains(type);
                        continue;
                    }
                    String key = rs.getString(2);
                    if (!"IN".equals(rs.getString(4)) ||
                            !Set.of("VARCHAR2", "CHAR", "NUMBER").contains(type))
                        throw new IllegalArgumentException("Parâmetro não suportado: " + key + " (" + type + ")");
                    args.put(key, type);
                }
            }
        }
        if (!found) throw new IllegalArgumentException("SQL Table Macro não encontrada ou sem acesso ao fonte.");
        var result = new LinkedHashMap<String,Object>();
        result.put("view", owner + "." + name);
        result.put("parameters", args);
        if (!query) return result;

        var binds = new ArrayList<Object>();
        for (var arg : args.entrySet()) {
            String value = form.get("arg." + arg.getKey());
            if (value == null || value.isBlank())
                throw new IllegalArgumentException("Informe o parâmetro " + arg.getKey());
            if ("NUMBER".equals(arg.getValue())) {
                if (!value.matches("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)"))
                    throw new IllegalArgumentException("Número inválido em " + arg.getKey());
                binds.add(new BigDecimal(value));
            } else binds.add(value);
        }
        for (String key : form.keySet())
            if (key.startsWith("filter.") || (key.startsWith("arg.") && !args.containsKey(key.substring(4))))
                throw new IllegalArgumentException("Assinatura diferente. Recarregue os parâmetros.");
        String placeholders = String.join(", ", Collections.nCopies(args.size(), "?"));
        return ViewQuery.execute(db, result, "SELECT * FROM " + target + "(" + placeholders + ")",
                binds, new LinkedHashMap<>());
    }
}
