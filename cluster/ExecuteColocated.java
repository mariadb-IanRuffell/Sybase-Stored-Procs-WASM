import java.sql.*;
import java.util.*;
import org.apache.ignite.client.IgniteClient;
import org.apache.ignite.compute.*;
import org.apache.ignite.deployment.DeploymentUnit;
import org.apache.ignite.table.Tuple;

/**
 * Checks the SQL EXECUTE ... COLOCATE statement on a cluster built with the patch (see build-patched-image.sh). Needs the Customer 360
 * tables (run ../implementation/GG-9-WASM-Sybase/run_customer360.sh with GG_CLUSTER=1 first) and the deployed unit.
 * For 40 customers it runs sp_customer_360 through EXECUTE ... COLOCATE 'CUSTOMER' KEY customer_id = n over JDBC and compares the node that
 * ran the job with the node the compute API picks for the same key, then shows how plain EXECUTE spreads.
 */
public class ExecuteColocated {
    static String env(String k, String d) { String v = System.getenv(k); return v == null ? d : v; }

    static String node(String json) { return json.replaceAll(".*\"node\":\"([^\"]+)\".*", "$1"); }

    public static void main(String[] a) throws Exception {
        String addrs = env("GG_ADDRS", "127.0.0.1:10800,127.0.0.1:10801,127.0.0.1:10802");
        int failures = 0;
        try (Connection c = DriverManager.getConnection(env("GG_JDBC", "jdbc:ignite:thin://" + addrs)); Statement s = c.createStatement()) {
            s.execute("DELETE FROM customer WHERE customer_id >= 10");
            for (int id = 10; id < 50; id++) {
                s.execute("INSERT INTO customer VALUES (" + id + ", 'C" + id + "', 'Test', 'c" + id + "@example.test', NULL, NULL, 'GB', 'STANDARD', 'BLUE', 0, FALSE, 'ACTIVE', "
                        + "LOCALTIMESTAMP, LOCALTIMESTAMP)");
            }
            try (IgniteClient client = IgniteClient.builder().addresses(addrs.split(",")).build()) {
                var job = JobDescriptor.<String, String>builder("example.sybase.SybaseWasmJob")
                        .units(new DeploymentUnit("sybase-wasm-example", "latest")).build();
                Map<String, Integer> colocatedNodes = new TreeMap<>(), anyNodes = new TreeMap<>();
                for (int id = 10; id < 50; id++) {
                    String args = "{\"procedure\":\"sp_customer_360\",\"parameters\":{\"customer_id\":" + id + "}}";
                    String owner = node(client.compute().execute(JobTarget.colocated("CUSTOMER", Tuple.create().set("CUSTOMER_ID", id)), job, args));
                    String viaSql = one(s, "EXECUTE 'example.sybase.SybaseWasmJob' UNITS 'sybase-wasm-example:latest' COLOCATE 'CUSTOMER' KEY customer_id = " + id
                            + " ARGS '" + args + "'");
                    String any = one(s, "EXECUTE 'example.sybase.SybaseWasmJob' UNITS 'sybase-wasm-example:latest' ARGS '" + args + "'");
                    boolean ok = node(viaSql).equals(owner) && viaSql.contains("\"status\":0");
                    if (!ok) { failures++; System.out.println("MISMATCH customer " + id + ": owner " + owner + ", EXECUTE ran on " + node(viaSql)); }
                    colocatedNodes.merge(node(viaSql), 1, Integer::sum);
                    anyNodes.merge(node(any), 1, Integer::sum);
                }
                System.out.println("EXECUTE ... COLOCATE ran on " + colocatedNodes + " (same node as the compute API's colocated target: " + (failures == 0) + ")");
                System.out.println("plain EXECUTE ran on         " + anyNodes);
            }
            try { one(s, "EXECUTE 'example.sybase.SybaseWasmJob' COLOCATE 'NO_SUCH_TABLE' KEY id = 1"); failures++; System.out.println("unknown table did not fail"); }
            catch (SQLException expected) { System.out.println("unknown table rejected: " + expected.getMessage().split("\n")[0]); }
        }
        System.out.println(failures == 0 ? "EXECUTE COLOCATE CHECKS PASSED" : "EXECUTE COLOCATE CHECKS FAILED: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    static String one(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) { r.next(); return r.getString(1); }
    }
}
