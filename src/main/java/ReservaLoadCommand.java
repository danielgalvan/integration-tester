import java.nio.file.*;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;

public final class ReservaLoadCommand {
    private static void printLine(String label, ReservaMetrics.Stats stats) {
        System.out.printf(java.util.Locale.ROOT,
                "%-16s %8d %10.2f %10.3f %10.3f %10.3f %10.3f %10.3f %10.3f%n",
                label, stats.count(), stats.tps(), stats.minMs(), stats.meanMs(),
                stats.p50Ms(), stats.p95Ms(), stats.p99Ms(), stats.maxMs());
    }

    static void printMetrics(ReservaMetrics.Report report) {
        System.out.printf(java.util.Locale.ROOT, "Janela medida: %.6f s%n", report.seconds());
        if (report.total().count() == 0) {
            System.out.println("Sem consultas validadas na fase medida.");
            return;
        }
        System.out.println("Tempos em ms");
        System.out.printf("%-16s %8s %10s %10s %10s %10s %10s %10s %10s%n",
                "Recorte", "Qtd", "TPS", "Min", "Media", "P50", "P95", "P99", "Max");
        printLine("Total", report.total());
        report.byType().forEach((type, stats) -> printLine(type.name(), stats));
        System.out.println("Por grupo da massa");
        report.byGroup().forEach(ReservaLoadCommand::printLine);
    }

    public static void main(String[] args) {
        try {
            if (!execute(args)) System.exit(1);
        } catch (Exception e) {
            // Não expor o conteúdo da massa nem detalhes da conexão.
            System.err.println("Falha na configuração ou leitura da massa: " + e.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static boolean execute(String[] args) throws Exception {
        Path folder = Path.of("private", "carga");
        var rows = ReservaDataset.read(folder.resolve("massa.jsonl"));
        System.out.println("Entradas válidas: " + rows.size());
        if (args.length == 0) {
            System.out.println("Validação local. Nenhuma conexão aberta.");
            return true;
        }
        if (args.length != 5 || !args[0].equals("--execute")) throw new IllegalArgumentException();
        var plan = new ReservaLoad.Plan(Integer.parseInt(args[1]), Integer.parseInt(args[2]),
                Integer.parseInt(args[3]), Integer.parseInt(args[4]));
        var target = destination(folder, new OracleConfig(OracleConfig.path()).targets);
        return runJob(createJob(plan, rows, target));
    }

    static OracleConfig.Target destination(Path folder, java.util.Map<String,OracleConfig.Target> profiles)
            throws java.io.IOException {
        var allowed = new Properties();
        try (var reader = Files.newBufferedReader(folder.resolve("homologacao.properties"))) {
            allowed.load(reader);
        }
        String alias = allowed.getProperty("alias", "").strip();
        String service = allowed.getProperty("service", "").strip();
        var target = profiles.values().stream().filter(t -> t.name().equalsIgnoreCase(alias))
                .findFirst().orElseThrow(() -> new java.io.IOException("Perfil indisponível"));
        if (service.isEmpty() || !service.equalsIgnoreCase(target.service()))
            throw new java.io.IOException("Destino fora da homologação configurada.");
        return target;
    }

    static ReservaLoad createJob(ReservaLoad.Plan plan, java.util.List<ReservaDataset.Row> rows,
                                 OracleConfig.Target target) {
        return new ReservaLoad(plan, rows, target.service(), () -> OracleJdbc.open(target.host(),
                target.port(), target.service(), target.user(), target.password(),
                (plan.timeoutSeconds() + 5) * 1000));
    }

    private static boolean runJob(ReservaLoad job) {
        var finished = new CountDownLatch(1);
        var hook = new Thread(() -> {
            job.cancel();
            try { finished.await(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            var result = job.run();
            System.out.printf("Aquecimento: %d | Validadas: %d/%d%n",
                    result.warmed(), result.completed(), result.planned());
            if (result.interruption() != null) System.err.println("Execução parcial. " + result.interruption());
            printMetrics(result.metrics());
            return result.interruption() == null && result.completed() == result.planned();
        } finally {
            finished.countDown();
            Runtime.getRuntime().removeShutdownHook(hook);
        }
    }
}
