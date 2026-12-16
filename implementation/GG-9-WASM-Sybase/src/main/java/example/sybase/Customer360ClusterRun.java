package example.sybase;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import org.apache.ignite.client.IgniteClient;

/**
 * Runs {@link Customer360Checks} against an already running cluster instead of an embedded node.
 * It drops and recreates the Customer 360 tables first.
 *   GG_ADDRS [127.0.0.1:10800,127.0.0.1:10801,127.0.0.1:10802]   SYBASE_UNIT_VERSION [latest]   SYBASE_TRACE [false]
 * Run: see cluster/README or the host README ("Customer 360 checks on the cluster").
 */
final class Customer360ClusterRun {
    public static void main(String[] args) throws Exception {
        String addresses = System.getenv().getOrDefault("GG_ADDRS", "127.0.0.1:10800,127.0.0.1:10801,127.0.0.1:10802");
        try (Connection c = DriverManager.getConnection("jdbc:ignite:thin://" + addresses.split(",")[0]); Statement s = c.createStatement()) {
            for (String t : new String[] {"customer_score", "loyalty_txn", "interaction", "payment", "order_item", "orders", "product",
                    "address", "customer", "loyalty_tier_rule", "id_seq"}) {
                s.execute("DROP TABLE IF EXISTS " + t);
            }
        }
        try (IgniteClient client = IgniteClient.builder().addresses(addresses.split(",")).build()) {
            Customer360Checks.run(client, Path.of(args.length > 0 ? args[0] : "."), new LinkedHashMap<>());
        }
        System.exit(0);
    }
}
