import java.util.*;

/** Cada trabalhador escreve apenas na própria faixa. O resumo é calculado após o término. */
final class ReservaMetrics {
    enum Type { CPF, CNPJ, CNPJ_ALFA, CAEPF, INVALIDO, INDEFINIDO }

    record Stats(int count, double tps, double minMs, double meanMs, double p50Ms,
                 double p95Ms, double p99Ms, double maxMs) {}
    record Report(double seconds, Stats total, Map<Type,Stats> byType, Map<String,Stats> byGroup) {}

    private final long[] times;
    private final Type[] types;
    private final List<ReservaDataset.Row> rows;
    private final long[] starts, ends;
    private final boolean[] started;

    ReservaMetrics(int workers, int iterations, List<ReservaDataset.Row> rows) {
        this.rows = rows;
        times = new long[workers * iterations];
        types = new Type[times.length];
        starts = new long[workers];
        ends = new long[workers];
        started = new boolean[workers];
    }

    static Type classify(ReservaDataset.Row row, String person) {
        if ("I".equals(row.status())) return Type.INVALIDO;
        String doc = row.document();
        if (doc == null) return Type.INDEFINIDO;
        int digits = 0;
        for (int i = 0; i < doc.length(); i++) {
            char c = doc.charAt(i);
            if (Character.isLetter(c)) return Type.CNPJ_ALFA;
            if (Character.isDigit(c)) digits++;
        }
        if (digits == 11) return Type.CPF;
        if (digits == 14 && "F".equals(person)) return Type.CAEPF;
        if (digits == 14 && "J".equals(person)) return Type.CNPJ;
        return Type.INDEFINIDO;
    }

    void start(int worker, long now) {
        starts[worker] = now;
        started[worker] = true;
    }

    void finish(int worker, long now) { ends[worker] = now; }

    void record(int slot, long nanos, Type type) {
        times[slot] = nanos;
        types[slot] = type;
    }

    Report report() {
        long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
        for (int i = 0; i < started.length; i++) {
            if (!started[i]) continue;
            first = Math.min(first, starts[i]);
            last = Math.max(last, ends[i]);
        }
        double seconds = last > first ? (last - first) / 1e9 : 0;
        var groups = new TreeSet<String>();
        var kinds = EnumSet.noneOf(Type.class);
        long[] scratch = new long[times.length];
        int n = 0;
        for (int i = 0; i < times.length; i++) {
            if (types[i] == null) continue;
            scratch[n++] = times[i];
            groups.add(rows.get(i % rows.size()).group());
            kinds.add(types[i]);
        }
        Stats total = summarize(scratch, n, seconds);
        var byType = new EnumMap<Type,Stats>(Type.class);
        var byGroup = new TreeMap<String,Stats>();
        for (Type type : kinds) {
            n = 0;
            for (int i = 0; i < times.length; i++)
                if (types[i] == type) scratch[n++] = times[i];
            byType.put(type, summarize(scratch, n, seconds));
        }
        for (String group : groups) {
            n = 0;
            for (int i = 0; i < times.length; i++)
                if (types[i] != null && group.equals(rows.get(i % rows.size()).group()))
                    scratch[n++] = times[i];
            byGroup.put(group, summarize(scratch, n, seconds));
        }
        return new Report(seconds, total, Collections.unmodifiableMap(byType),
                Collections.unmodifiableMap(byGroup));
    }

    private static Stats summarize(long[] values, int n, double seconds) {
        if (n == 0) return new Stats(0,0,0,0,0,0,0,0);
        Arrays.sort(values, 0, n);
        double sum = 0;
        for (int i = 0; i < n; i++) sum += values[i];
        return new Stats(n, seconds > 0 ? n / seconds : 0, values[0] / 1e6, sum / n / 1e6,
                percentile(values,n,50), percentile(values,n,95), percentile(values,n,99),
                values[n-1] / 1e6);
    }

    private static double percentile(long[] sorted, int n, int p) {
        return sorted[(n * p + 99) / 100 - 1] / 1e6;
    }
}
