import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** Formato JSONL restrito produzido pelo gerador local, sem coerção dos binds. */
final class ReservaDataset {
    record Row(String group, Integer scenario, String unimed, String document,
               String contract, String status) {
        @Override public String toString() { return group + " #" + scenario; }
    }

    private static final Set<String> GROUPS = Set.of("CPF", "CNPJ", "CAEPF", "ALFA", "MULTI", "I", "N");
    private static final Set<String> KEYS = Set.of("grupo", "cenario", "codUnimed",
            "cpfCnpj", "idSistemaGestao", "situacao");
    private static final Pattern FIELD = Pattern.compile(
            "\\s*\"([a-zA-Z]+)\"\\s*:\\s*(null|[1-9][0-9]*|\"[a-zA-Z0-9 ./-]*\")\\s*([,}])");

    static List<Row> read(Path file) throws IOException {
        var rows = new ArrayList<Row>();
        try (var reader = Files.newBufferedReader(file)) {
            String line;
            while ((line = reader.readLine()) != null) {
                try {
                    rows.add(parse(line.strip()));
                } catch (IllegalArgumentException e) {
                    throw new IOException("Massa inválida na linha " + (rows.size() + 1));
                }
            }
        }
        if (rows.isEmpty()) throw new IOException("Massa vazia");
        return List.copyOf(rows);
    }

    private static Row parse(String line) {
        if (!line.startsWith("{")) throw new IllegalArgumentException();
        var m = FIELD.matcher(line);
        var fields = new HashMap<String,String>();
        int pos = 1;
        while (true) {
            if (!m.region(pos, line.length()).lookingAt()) throw new IllegalArgumentException();
            String key = m.group(1), value = m.group(2);
            if (!KEYS.contains(key) || fields.containsKey(key)) throw new IllegalArgumentException();
            if (value.equals("null")) value = null;
            else if (key.equals("cenario")) Integer.parseInt(value);
            else if (value.startsWith("\"")) value = value.substring(1, value.length()-1);
            else throw new IllegalArgumentException();
            fields.put(key, value);
            pos = m.end();
            if (m.group(3).equals("}")) break;
        }
        String group = fields.get("grupo"), status = fields.get("situacao");
        String contract = fields.get("idSistemaGestao"), scenario = fields.get("cenario");
        String unit = fields.get("codUnimed"), doc = fields.get("cpfCnpj");
        if (pos != line.length() || !fields.keySet().equals(KEYS)
                || group == null || !GROUPS.contains(group) || unit == null || unit.isBlank()
                || status == null || !status.matches("A|EA|C|R|N|I")
                || (contract == null) != (status.equals("N") || status.equals("I"))
                || (contract != null && !contract.matches("[0-9]+"))
                || (!status.equals("I") && (doc == null || doc.isBlank())))
            throw new IllegalArgumentException();
        return new Row(group, scenario == null ? null : Integer.valueOf(scenario), unit, doc, contract, status);
    }
}
