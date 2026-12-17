import java.math.BigDecimal;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

final class ViewQuery {
    private static final Pattern NAME = Pattern.compile("[A-Z][A-Z0-9_$#]{0,127}", Pattern.CASE_INSENSITIVE);
    private static final int LIMIT = 500;

    static String identifier(String text) {
        if (!NAME.matcher(text).matches())
            throw new IllegalArgumentException("Use nomes Oracle simples, sem aspas.");
        return "\"" + text + "\"";
    }

    static Map<String,Object> run(Connection db, String input, Map<String,String> form, boolean query)
            throws SQLException {
        String[] parts = input.strip().toUpperCase(Locale.ROOT).split("\\.", -1);
        if (parts.length > 2) throw new IllegalArgumentException("Informe VIEW ou SCHEMA.VIEW.");
        String view = parts[parts.length - 1];
        String owner = parts.length == 2 ? parts[0] : null;
        identifier(view);
        if (owner != null) identifier(owner);
        var columns = new LinkedHashMap<String,String>();
        String catalog = """
            SELECT c.owner, c.column_name, c.data_type
              FROM all_tab_columns c, all_views v
             WHERE v.owner = c.owner
               AND v.view_name = c.table_name
               AND c.owner = NVL(?, SYS_CONTEXT('USERENV','CURRENT_SCHEMA'))
               AND c.table_name = ?
             ORDER BY c.column_id
            """;
        try (var stmt = db.prepareStatement(catalog)) {
            stmt.setQueryTimeout(15);
            stmt.setString(1, owner);
            stmt.setString(2, view);
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    owner = rs.getString(1);
                    columns.put(rs.getString(2), rs.getString(3));
                }
            }
        }
        if (columns.isEmpty()) throw new IllegalArgumentException("View não encontrada ou sem acesso.");
        var result = new LinkedHashMap<String,Object>();
        result.put("view", owner + "." + view);
        result.put("columns", columns);
        if (!query) return result;

        var select = new StringJoiner(", ");
        for (var column : columns.entrySet()) {
            String id = identifier(column.getKey());
            String type = column.getValue();
            if (type.equals("DATE")) select.add("TO_CHAR(" + id + ", 'YYYY-MM-DD HH24:MI:SS')");
            else if (type.startsWith("TIMESTAMP")) {
                String zone = type.contains("WITH TIME ZONE") ? " TZH:TZM" : "";
                select.add("TO_CHAR(" + id + ", 'YYYY-MM-DD HH24:MI:SS.FF" + zone + "')");
            } else if (Set.of("NUMBER","FLOAT","CHAR","VARCHAR2","NCHAR","NVARCHAR2","CLOB","NCLOB").contains(type))
                select.add(id);
            else throw new IllegalArgumentException("Tipo de retorno não suportado: " + type);
        }
        var conditions = new StringJoiner(" AND ");
        var binds = new ArrayList<Object>();
        for (var field : form.entrySet()) {
            if (!field.getKey().startsWith("filter.")) continue;
            String name = field.getKey().substring(7);
            String type = columns.get(name);
            String value = field.getValue();
            if (type == null || value.isEmpty()) throw new IllegalArgumentException("Filtro inválido: " + name);
            conditions.add(identifier(name) + " = ?");
            switch (type) {
                case "NUMBER", "FLOAT" -> {
                    if (!value.matches("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)"))
                        throw new IllegalArgumentException("Número inválido em " + name);
                    binds.add(new BigDecimal(value));
                }
                case "CHAR", "VARCHAR2", "NCHAR", "NVARCHAR2" -> binds.add(value);
                default -> throw new IllegalArgumentException("Filtro não suportado em " + name);
            }
        }
        if (binds.isEmpty()) throw new IllegalArgumentException("Informe pelo menos um filtro.");
        String sql = "SELECT " + select + " FROM " + identifier(owner) + "." + identifier(view)
                + " WHERE " + conditions;
        return execute(db, result, sql, binds, columns);
    }

    static Map<String,Object> execute(Connection db, Map<String,Object> result, String sql,
                                      List<Object> binds, Map<String,String> columns) throws SQLException {
        var rows = new ArrayList<List<String>>();
        int remaining = 2_000_000;
        try (var stmt = db.prepareStatement(sql)) {
            stmt.setQueryTimeout(25);
            stmt.setMaxRows(LIMIT + 1);
            for (int i = 0; i < binds.size(); i++) {
                if (binds.get(i) instanceof BigDecimal n) stmt.setBigDecimal(i + 1, n);
                else stmt.setString(i + 1, (String) binds.get(i));
            }
            try (var rs = stmt.executeQuery()) {
                if (columns.isEmpty()) {
                    var meta = rs.getMetaData();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        String name = meta.getColumnLabel(i);
                        String type = meta.getColumnTypeName(i);
                        if (columns.putIfAbsent(name, type) != null)
                            throw new IllegalArgumentException("Coluna duplicada no retorno: " + name);
                    }
                    result.put("columns", columns);
                }
                while (rs.next()) {
                    if (rows.size() == LIMIT) {
                        result.put("truncated", true);
                        break;
                    }
                    var row = new ArrayList<String>();
                    int i = 0;
                    for (String type : columns.values()) {
                        i++;
                        String value;
                        if (type.equals("CLOB") || type.equals("NCLOB")) {
                            Clob lob = rs.getClob(i);
                            value = null;
                            if (lob != null) {
                                try {
                                    int size = (int)Math.min(lob.length(), remaining + 1L);
                                    value = size == 0 ? "" : lob.getSubString(1, size);
                                } finally { lob.free(); }
                            }
                        } else if (type.equals("NUMBER") || type.equals("FLOAT")) {
                            BigDecimal number = rs.getBigDecimal(i);
                            value = number == null ? null : number.toPlainString();
                        } else value = rs.getString(i);
                        remaining -= 1 + (value == null ? 0 : value.length());
                        if (remaining < 0) throw new IllegalArgumentException("Resposta muito grande. Refine os filtros.");
                        row.add(value);
                    }
                    rows.add(row);
                }
            }
        }
        result.put("rows", rows);
        return result;
    }
}
