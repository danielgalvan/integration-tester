import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/** Shared Oracle Thin connection factory. The caller owns the transaction and connection. */
final class OracleJdbc {
    private OracleJdbc() {}

    static Connection open(String host, String port, String service, String user,
                           String password, int readTimeoutMs) throws SQLException {
        String url = "jdbc:oracle:thin:@//" + host + ":" + port + "/" + service;
        Properties options = new Properties();
        options.setProperty("user", user);
        options.setProperty("password", password);
        options.setProperty("oracle.net.CONNECT_TIMEOUT", "8000");
        options.setProperty("oracle.jdbc.ReadTimeout", Integer.toString(readTimeoutMs));
        try {
            return DriverManager.getConnection(url, options);
        } catch (SQLException error) {
            if (error.getErrorCode() == 17868) {
                throw new SQLException("ORA-17868: Host desconhecido. Verifique o DNS e a VPN "
                        + "no ambiente que iniciou o Java.", error.getSQLState(), 17868, error);
            }
            throw error;
        }
    }
}
