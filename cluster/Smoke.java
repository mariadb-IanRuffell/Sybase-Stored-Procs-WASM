import java.nio.file.*;
import java.sql.*;
import org.apache.ignite.client.IgniteClient;
import org.apache.ignite.compute.*;
import org.apache.ignite.deployment.DeploymentUnit;

/**
 * GridGain-only smoke test, no Sybase needed: creates the Customer 360 tables, loads a few rows and runs the compiled
 * procedures through the deployed unit.   java Smoke.java <generated/customer360-schema.sql>
 * Environment: GG_JDBC [jdbc:ignite:thin://127.0.0.1:10800], GG_ADDRS [127.0.0.1:10800,127.0.0.1:10801,127.0.0.1:10802]
 */
public class Smoke {
    static String env(String k, String d) { String v = System.getenv(k); return v == null ? d : v; }

    public static void main(String[] a) throws Exception {
        try (Connection c = DriverManager.getConnection(env("GG_JDBC", "jdbc:ignite:thin://127.0.0.1:10800")); Statement s = c.createStatement()) {
            for (String t : new String[] {"customer_score", "loyalty_txn", "interaction", "payment", "order_item", "orders", "product", "address", "customer", "loyalty_tier_rule", "id_seq"})
                s.execute("DROP TABLE IF EXISTS " + t);
            for (String sql : Files.readString(Path.of(a[0])).split(";\\s*\n")) if (!sql.isBlank()) s.execute(sql);
            s.execute("INSERT INTO loyalty_tier_rule VALUES ('BLUE', 0, 1), ('SILVER', 5000, 1.25), ('GOLD', 20000, 1.5)");
            s.execute("INSERT INTO customer VALUES (1, 'Aisha', 'Haddad', 'aisha@example.com', NULL, NULL, 'AE', 'PREMIUM', 'BLUE', 0, TRUE, 'ACTIVE', "
                    + "TIMESTAMP '2026-01-01 00:00:00', TIMESTAMP '2026-01-01 00:00:00')");
            s.execute("INSERT INTO product VALUES (1, 'FLI-001', 'Economy Saver', 'FLIGHT', 1200, 800, TRUE)");
            s.execute("UPDATE id_seq SET next_id = 100 WHERE name IN ('order_id', 'order_item_id', 'payment_id', 'loyalty_txn_id')");
        }
        try (IgniteClient client = IgniteClient.builder().addresses(env("GG_ADDRS", "127.0.0.1:10800,127.0.0.1:10801,127.0.0.1:10802").split(",")).build()) {
            var d = JobDescriptor.<String, String>builder("example.sybase.SybaseWasmJob")
                    .units(new DeploymentUnit("sybase-wasm-example", "latest"))
                    .options(JobExecutionOptions.builder().maxRetries(0).build()).build();
            for (String request : new String[] {
                    "{\"procedure\":\"sp_customer_360\",\"parameters\":{\"customer_id\":1}}",
                    "{\"procedure\":\"sp_customer_360\",\"parameters\":{\"customer_id\":999}}",
                    "{\"procedure\":\"sp_create_order\",\"parameters\":{\"customer_id\":1}}",
                    "{\"procedure\":\"sp_add_order_item\",\"parameters\":{\"order_id\":100,\"product_id\":1,\"qty\":2}}",
                    "{\"procedure\":\"sp_complete_order\",\"parameters\":{\"order_id\":100,\"payment_method\":\"CARD\"}}",
                    "{\"procedure\":\"sp_recalc_loyalty_tier\",\"parameters\":{\"customer_id\":1}}"}) {
                String reply = client.compute().execute(JobTarget.anyNode(client.cluster().nodes()), d, request);
                System.out.println(request + "\n  -> " + (reply.length() > 400 ? reply.substring(0, 400) + "..." : reply));
            }
        }
        System.exit(0);
    }
}
