import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class ReservaLoadTest {
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }

    static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    static ResultSet result(String service, boolean duplicate, boolean wrong) {
        var cursor = new AtomicInteger();
        return proxy(ResultSet.class, (o,m,a) -> switch(m.getName()) {
            case "next" -> cursor.incrementAndGet() <= (duplicate ? 2 : 1);
            case "getString" -> service != null ? service :
                    "situacao".equals(a[0]) ? (wrong ? "N" : "I") : null;
            case "close" -> null;
            default -> throw new IllegalStateException(m.getName());
        });
    }

    static class Fake implements ReservaLoad.Connections {
        final String mode;
        final AtomicInteger opens = new AtomicInteger(), closes = new AtomicInteger(),
                rollbacks = new AtomicInteger(), prepared = new AtomicInteger(), released = new AtomicInteger();
        final List<String> calls = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch inside = new CountDownLatch(2), cancelled = new CountDownLatch(1);
        Fake(String mode) { this.mode = mode; }

        public Connection open() throws SQLException {
            int n = opens.incrementAndGet();
            if (mode.equals("open") && n == 2) throw new SQLException("offline");
            return proxy(Connection.class, (o,m,a) -> switch(m.getName()) {
                case "setAutoCommit" -> { check(Boolean.FALSE.equals(a[0])); yield null; }
                case "createStatement" -> proxy(Statement.class, (x,y,z) -> switch(y.getName()) {
                    case "execute" -> { check(z[0].equals("set transaction read only")); yield false; }
                    case "executeQuery" -> result(mode.equals("service") ? "other" : "test", false, false);
                    case "setQueryTimeout","close" -> null;
                    default -> throw new IllegalStateException(y.getName());
                });
                case "prepareStatement" -> {
                    check(a[0].equals("select * from autcom_reserva_mercado(?,?)"));
                    prepared.incrementAndGet();
                    yield statement();
                }
                case "rollback" -> { rollbacks.incrementAndGet(); yield null; }
                case "close" -> { closes.incrementAndGet(); yield null; }
                default -> throw new IllegalStateException(m.getName());
            });
        }

        PreparedStatement statement() {
            String[] binds = new String[2];
            return proxy(PreparedStatement.class, (o,m,a) -> switch(m.getName()) {
                case "hashCode" -> System.identityHashCode(o);
                case "equals" -> o == a[0];
                case "setString" -> { binds[(int)a[0]-1]=(String)a[1]; yield null; }
                case "setQueryTimeout" -> { check(a[0].equals(3)); yield null; }
                case "cancel" -> { cancelled.countDown(); yield null; }
                case "close" -> { released.incrementAndGet(); yield null; }
                case "executeQuery" -> {
                    calls.add(binds[0]+":"+binds[1]);
                    if (mode.equals("timeout")) throw new SQLTimeoutException();
                    if (mode.equals("cancel")) {
                        inside.countDown();
                        if (!cancelled.await(3,TimeUnit.SECONDS)) throw new SQLException();
                        throw new SQLException("cancelled");
                    }
                    yield result(null,mode.equals("duplicate"),mode.equals("wrong"));
                }
                default -> throw new IllegalStateException(m.getName());
            });
        }
    }

    static void test(String mode) throws Exception {
        var fake = new Fake(mode);
        var rows = Arrays.asList(null,"  ","000","ABC").stream()
                .map(d -> new ReservaDataset.Row("I",null,"032",d,null,"I")).toList();
        var job = new ReservaLoad(new ReservaLoad.Plan(2,4,1,3),rows,"test",fake);
        var future = CompletableFuture.supplyAsync(job::run);
        if (mode.equals("cancel")) {
            check(fake.inside.await(2,TimeUnit.SECONDS));
            job.cancel();
        }
        var result = future.get(5,TimeUnit.SECONDS);
        check(result.metrics().total().count()==result.completed());
        check(fake.closes.get()==fake.rollbacks.get() && fake.released.get()==fake.prepared.get());
        if (mode.equals("ok")) {
            check(result.interruption()==null && result.completed()==8 && result.warmed()==2);
            check(result.metrics().byType().get(ReservaMetrics.Type.INVALIDO).count()==8);
            check(result.metrics().byGroup().get("I").count()==8);
            check(result.metrics().seconds()>0 && result.metrics().total().tps()>0);
            check(fake.opens.get()==2 && fake.prepared.get()==2 && fake.closes.get()==2);
            check(fake.calls.size()==10);
            for (var row:rows) check(Collections.frequency(fake.calls,"032:"+row.document())>=2);
        } else {
            check(result.interruption()!=null && result.completed()==0);
            check(result.metrics().byGroup().isEmpty() && result.metrics().byType().isEmpty());
            if (mode.equals("open") || mode.equals("service")) check(fake.calls.isEmpty());
            if (mode.equals("cancel")) check(fake.cancelled.getCount()==0);
        }
        System.out.println(mode+" OK");
    }

    static void metrics() {
        var cpf = new ReservaDataset.Row("MULTI",null,"032","000.000.000-00","1","A");
        var pj = new ReservaDataset.Row("N",null,"032","00.000.000/0000-00",null,"N");
        var alfa = new ReservaDataset.Row("ALFA",null,"032","00.abc.000/0000-00","2","EA");
        var caepf = new ReservaDataset.Row("CAEPF",null,"032","000.000.000/000-00","3","A");
        check(ReservaMetrics.classify(cpf,"F")==ReservaMetrics.Type.CPF);
        check(ReservaMetrics.classify(pj,"J")==ReservaMetrics.Type.CNPJ);
        check(ReservaMetrics.classify(alfa,"J")==ReservaMetrics.Type.CNPJ_ALFA);
        check(ReservaMetrics.classify(caepf,"F")==ReservaMetrics.Type.CAEPF);

        var meter = new ReservaMetrics(2,50,List.of(cpf,pj));
        check(meter.report().total().count()==0 && meter.report().seconds()==0);
        meter.start(0,0);
        meter.start(1,500_000_000L);
        for(int i=0;i<100;i++)
            meter.record(i,(100-i)*1_000_000L,i%2==0 ? ReservaMetrics.Type.CPF : ReservaMetrics.Type.CNPJ);
        meter.finish(0,1_500_000_000L);
        meter.finish(1,2_000_000_000L);
        var report=meter.report();
        var stats=report.total();
        check(report.seconds()==2 && stats.tps()==50 && stats.count()==100);
        check(stats.minMs()==1 && stats.maxMs()==100 && stats.meanMs()==50.5);
        check(stats.p50Ms()==50 && stats.p95Ms()==95 && stats.p99Ms()==99);
        check(report.byType().get(ReservaMetrics.Type.CNPJ).p95Ms()==95);
        check(report.byGroup().get("MULTI").p99Ms()==100);
        check(report.byGroup().get("N").tps()==25);

        var partial = new ReservaMetrics(2,10,List.of(cpf,pj));
        partial.start(1,100);
        partial.record(1,500_000,ReservaMetrics.Type.CNPJ);
        partial.finish(1,1_000_000_100L);
        var one=partial.report().total();
        check(one.count()==1 && one.tps()==1 && one.p99Ms()==0.5 && one.p50Ms()==0.5);
        System.out.println("Metricas OK");
    }

    public static void main(String[] args) throws Exception {
        metrics();
        var file = Files.createTempFile("reserva-test-", ".jsonl");
        try {
            String sample = """
                {"grupo":"I","cenario":30,"codUnimed":"032","cpfCnpj":null,"idSistemaGestao":null,"situacao":"I"}
                """;
            Files.writeString(file,sample);
            check(ReservaDataset.read(file).get(0).document()==null);
            Files.writeString(file,sample.replace("\"032\"","32"));
            try { ReservaDataset.read(file); throw new AssertionError(); }
            catch (java.io.IOException expected) { check(expected.getMessage().endsWith("1")); }
        } finally { Files.deleteIfExists(file); }
        for (var mode:List.of("ok","open","service","timeout","wrong","duplicate","cancel")) test(mode);
    }
}
