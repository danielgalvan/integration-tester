import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

final class ReservaLoadWeb {
    private final Path folder = Path.of("private", "carga");
    private final Map<String,OracleConfig.Target> profiles;
    private ReservaLoad running;
    private String id = "";
    private long started;
    private Map<String,Object> last = Map.of();

    ReservaLoadWeb(Map<String,OracleConfig.Target> profiles) { this.profiles = profiles; }

    private record Input(OracleConfig.Target target, List<ReservaDataset.Row> rows) {}

    private Input load() {
        try {
            return new Input(ReservaLoadCommand.destination(folder, profiles),
                    ReservaDataset.read(folder.resolve("massa.jsonl")));
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("Confira o perfil ativo, homologacao.properties e massa.jsonl em private/carga.");
        }
    }

    synchronized Map<String,Object> status() {
        var out = new LinkedHashMap<String,Object>(last);
        out.put("id", id);
        out.put("active", running != null);
        if (running == null) {
            try {
                var input = load();
                out.put("alias", input.target().name());
                out.put("size", input.rows().size());
            } catch (IllegalStateException e) {
                out.put("warning", e.getMessage());
            }
        } else {
            out.put("done", running.completed());
            out.put("warmed", running.warmed());
            out.put("seconds", (System.nanoTime()-started)/1e9);
            out.put("phase", running.stopping() ? "Interrompendo" :
                    running.preparing() ? "Preparando sessões" :
                    running.warmed() < (int)last.get("warmTotal") ? "Aquecendo" : "Executando");
        }
        return out;
    }

    synchronized Map<String,Object> change(boolean start, Map<String,String> form) {
        if (!id.equals(form.get("id"))) throw new IllegalStateException("O teste mudou. Atualize a página.");
        if (!start) {
            if (running == null) throw new IllegalStateException("Não há teste em execução.");
            var job = running;
            new Thread(job::cancel, "reserva-stop").start();
            return status();
        }
        if (running != null) throw new IllegalStateException("Já existe um teste em execução.");
        if (!"true".equals(form.get("confirm"))) throw new IllegalArgumentException();
        var plan = new ReservaLoad.Plan(Integer.parseInt(form.get("workers")),
                Integer.parseInt(form.get("iterations")), Integer.parseInt(form.get("warmup")),
                Integer.parseInt(form.get("timeout")));
        var input = load();
        if (!input.target().name().equals(form.get("alias")))
            throw new IllegalStateException("O ambiente mudou. Atualize a página.");
        var job = ReservaLoadCommand.createJob(plan, input.rows(), input.target());
        id = UUID.randomUUID().toString();
        last = new LinkedHashMap<>();
        // Preserva os dados desta execução mesmo se a configuração local mudar.
        last.put("startedAt", java.time.OffsetDateTime.now().withNano(0).toString());
        last.put("runAlias", input.target().name());
        last.put("runSize", input.rows().size());
        last.put("alias", input.target().name());
        last.put("size", input.rows().size());
        last.put("workers", plan.workers());
        last.put("iterations", plan.iterations());
        last.put("warmup", plan.warmup());
        last.put("timeout", plan.timeoutSeconds());
        last.put("planned", plan.workers()*plan.iterations());
        last.put("warmTotal", plan.workers()*plan.warmup());
        running = job;
        started = System.nanoTime();
        new Thread(() -> execute(job), "reserva-load").start();
        return status();
    }

    private void execute(ReservaLoad job) {
        var result = new LinkedHashMap<String,Object>();
        try {
            var run = job.run();
            result.put("error", run.interruption());
            result.put("seconds", run.metrics().seconds());
            var stats = new ArrayList<Map<String,Object>>();
            stats.add(line("Geral", "Total", run.metrics().total()));
            run.metrics().byType().forEach((k,v) -> stats.add(line("Documento", k.name(), v)));
            run.metrics().byGroup().forEach((k,v) -> stats.add(line("Massa", k, v)));
            result.put("stats", stats);
        } catch (RuntimeException e) {
            result.put("error", "Falha interna na execução.");
        } finally {
            synchronized (this) {
                last.putAll(result);
                last.put("done", job.completed());
                last.put("warmed", job.warmed());
                last.put("phase", last.get("error") == null ? "Concluído" : "Interrompido");
                running = null;
            }
        }
    }

    private static Map<String,Object> line(String scope, String label, ReservaMetrics.Stats s) {
        return Map.of("scope",scope,"label",label,"values",List.of(s.count(),s.tps(),s.minMs(),
                s.meanMs(),s.p50Ms(),s.p95Ms(),s.p99Ms(),s.maxMs()));
    }
}
