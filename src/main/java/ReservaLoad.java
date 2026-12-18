import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Uma execução por instância. O chamador pode cancelar a partir de outra thread. */
final class ReservaLoad {
    record Plan(int workers, int iterations, int warmup, int timeoutSeconds) {
        Plan {
            if (workers < 1 || workers > 50 || iterations < 1 || iterations > 100000
                    || warmup < 0 || warmup > 1000 || timeoutSeconds < 1 || timeoutSeconds > 300)
                throw new IllegalArgumentException("Plano fora dos limites");
        }
    }
    record Result(int planned, int completed, int warmed, String interruption,
                  ReservaMetrics.Report metrics) {}
    interface Connections { Connection open() throws SQLException; }
    private static final String SQL = "select * from autcom_reserva_mercado(?,?)";
    private final Plan plan;
    private final List<ReservaDataset.Row> rows;
    private final String service;
    private final Connections connections;
    private final ReservaMetrics metrics;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicReference<String> stop = new AtomicReference<>();
    private final AtomicInteger completed = new AtomicInteger(), warmed = new AtomicInteger();
    private final Set<PreparedStatement> active = ConcurrentHashMap.newKeySet();
    private final CountDownLatch ready, hot;

    ReservaLoad(Plan plan, List<ReservaDataset.Row> rows, String service, Connections connections) {
        if (rows.isEmpty() || service.isBlank()) throw new IllegalArgumentException();
        this.plan = plan;
        this.rows = List.copyOf(rows);
        this.service = service;
        this.connections = connections;
        metrics = new ReservaMetrics(plan.workers(), plan.iterations(), this.rows);
        ready = new CountDownLatch(plan.workers());
        hot = new CountDownLatch(plan.workers());
    }

    void cancel() { interruptRun("Cancelado"); }
    int completed() { return completed.get(); }
    int warmed() { return warmed.get(); }
    boolean stopping() { return stop.get() != null; }
    boolean preparing() { return ready.getCount() > 0; }

    private void interruptRun(String reason) {
        if (!stop.compareAndSet(null, reason)) return;
        for (var gate : List.of(ready, hot)) while (gate.getCount() > 0) gate.countDown();
        for (var statement : active) {
            try { statement.cancel(); } catch (SQLException ignored) { /* fechamento concorrente */ }
        }
    }

    Result run() {
        if (!started.compareAndSet(false, true)) throw new IllegalStateException("Execução já iniciada");
        var pool = Executors.newFixedThreadPool(plan.workers());
        boolean interrupted = false;
        try {
            for (int i = 0; i < plan.workers(); i++) {
                int worker = i;
                pool.execute(() -> work(worker));
            }
        } finally {
            pool.shutdown();
            while (!pool.isTerminated()) {
                try { pool.awaitTermination(1, TimeUnit.SECONDS); }
                catch (InterruptedException e) { interrupted = true; cancel(); }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        return new Result(plan.workers() * plan.iterations(), completed.get(), warmed.get(),
                stop.get(), metrics.report());
    }

    private void work(int worker) {
        if (stop.get() != null) return;
        try (var db = connections.open()) {
            db.setAutoCommit(false);
            try {
                try (var s = db.createStatement()) {
                    s.setQueryTimeout(plan.timeoutSeconds());
                    s.execute("set transaction read only");
                    try (var r = s.executeQuery("select sys_context('USERENV','SERVICE_NAME') from dual")) {
                        if (!r.next() || !service.equalsIgnoreCase(r.getString(1))) {
                            interruptRun("Serviço Oracle diferente da homologação");
                            return;
                        }
                    }
                }
                try (var p = db.prepareStatement(SQL)) {
                    p.setQueryTimeout(plan.timeoutSeconds());
                    ready.countDown();
                    ready.await();
                    phase(worker, p, plan.warmup(), false);
                    hot.countDown();
                    hot.await();
                    if (stop.get() == null) {
                        metrics.start(worker, System.nanoTime());
                        try {
                            phase(worker, p, plan.iterations(), true);
                        } finally {
                            metrics.finish(worker, System.nanoTime());
                        }
                    }
                }
            } finally {
                db.rollback();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancel();
        } catch (SQLException e) {
            interruptRun((e instanceof SQLTimeoutException || e.getErrorCode() == 1013
                    ? "Timeout ou cancelamento JDBC" : "Erro JDBC") + " (código " + e.getErrorCode() + ")");
        } catch (RuntimeException e) {
            interruptRun("Falha interna: " + e.getClass().getSimpleName());
        }
    }

    private void phase(int worker, PreparedStatement p, int iterations, boolean measure)
            throws SQLException {
        for (int i = 0; i < iterations && stop.get() == null; i++) {
            // Intercala as posições para manter a distribuição global em ciclos completos.
            int slot = i * plan.workers() + worker;
            int index = slot % rows.size();
            var row = rows.get(index);
            p.setString(1, row.unimed());
            p.setString(2, row.document());
            boolean match;
            String person;
            long start, elapsed;
            active.add(p);
            try {
                if (stop.get() != null) return;
                start = System.nanoTime();
                try (var r = p.executeQuery()) {
                    boolean found = r.next();
                    person = found ? r.getString("tipo") : null;
                    match = found && Objects.equals(row.contract(), r.getString("idSistemaGestao"))
                            && row.status().equals(r.getString("situacao")) && !r.next();
                }
                elapsed = System.nanoTime() - start;
            } finally {
                active.remove(p);
            }
            if (!match) {
                interruptRun("Divergência na linha " + (index + 1));
                return;
            }
            if (measure) {
                metrics.record(slot, elapsed, ReservaMetrics.classify(row, person));
                completed.incrementAndGet();
            } else {
                warmed.incrementAndGet();
            }
        }
    }
}
