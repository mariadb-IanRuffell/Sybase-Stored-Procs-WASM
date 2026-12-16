import java.nio.file.*;
import java.sql.*;
import java.util.*;

/**
 * Keeps the parity harness standalone: loads the reference schema into Sybase ASE and copies Sybase's rows into GridGain 9
 * over JDBC. Nothing else is needed to put both systems in the same state.
 *   ase-setup <dir>      run 01_schema.sql, 02_seed.sql, 03_procs.sql from <dir> on ASE (batches split on "go")
 *   gg-sync <schema.sql> drop and recreate the GridGain tables from the generated schema, copy every row from ASE,
 *                        point the id_seq counters past the copied ids, and check the row counts match
 * Environment: ASE_URL, ASE_USER, ASE_PASSWORD, GG_JDBC.
 */
public class Sync {
    static final String[] TABLES = {"loyalty_tier_rule", "customer", "address", "product", "orders", "order_item", "payment",
            "interaction", "loyalty_txn", "customer_score"};
    /** counter name in id_seq, table, id column */
    static final String[][] COUNTERS = {{"customer_id", "customer", "customer_id"}, {"address_id", "address", "address_id"},
            {"product_id", "product", "product_id"}, {"order_id", "orders", "order_id"}, {"order_item_id", "order_item", "order_item_id"},
            {"payment_id", "payment", "payment_id"}, {"interaction_id", "interaction", "interaction_id"},
            {"loyalty_txn_id", "loyalty_txn", "txn_id"}};
    /** GridGain's order_item and payment carry the colocation key customer_id, which Sybase's do not: take it from the order. */
    static final Map<String, String> QUERY = Map.of(
            "order_item", "select i.order_item_id, i.order_id, i.product_id, i.qty, i.unit_price, i.line_total, o.customer_id "
                    + "from order_item i join orders o on o.order_id = i.order_id",
            "payment", "select p.payment_id, p.order_id, p.method, p.amount, p.status, p.paid_at, o.customer_id "
                    + "from payment p join orders o on o.order_id = p.order_id");

    static String env(String k, String d) { String v = System.getenv(k); return v == null ? d : v; }

    public static void main(String[] a) {
        try {
            try (Connection ase = DriverManager.getConnection(env("ASE_URL", "jdbc:jtds:sybase://127.0.0.1:5000/testdb"),
                    env("ASE_USER", "tester"), env("ASE_PASSWORD", "guest1234"))) {
                if (a[0].equals("ase-setup")) {
                    for (String f : new String[] {"01_schema.sql", "02_seed.sql", "03_procs.sql"}) script(ase, Path.of(a[1], f));
                } else {
                    try (Connection gg = DriverManager.getConnection(env("GG_JDBC", "jdbc:ignite:thin://127.0.0.1:10800"))) {
                        sync(ase, gg, Path.of(a[1]));
                    }
                }
            }
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(2);
        }
        System.exit(0);
    }

    static void script(Connection ase, Path file) throws Exception {
        System.out.println("ase: " + file.getFileName());
        StringBuilder batch = new StringBuilder();
        for (String line : Files.readAllLines(file)) {
            if (line.trim().equalsIgnoreCase("go")) { run(ase, batch); batch.setLength(0); }
            else batch.append(line).append('\n');
        }
        run(ase, batch);
    }

    static void run(Connection c, StringBuilder batch) throws SQLException {
        if (batch.toString().isBlank()) return;
        try (Statement s = c.createStatement()) {
            s.execute(batch.toString());
        } catch (SQLException e) {
            System.out.println("   failed: " + e.getMessage().strip() + "\n   in: " + batch.toString().strip().split("\n")[0]);
            throw e;
        }
    }

    static void sync(Connection ase, Connection gg, Path schema) throws Exception {
        try (Statement s = gg.createStatement()) {
            for (String t : TABLES) s.execute("DROP TABLE IF EXISTS " + t);
            s.execute("DROP TABLE IF EXISTS id_seq");
            for (String sql : Files.readString(schema).split(";\\s*\n")) if (!sql.isBlank()) s.execute(sql);
        }
        for (String t : TABLES) {
            long n = copy(ase, gg, t, QUERY.getOrDefault(t, "select * from " + t));
            System.out.printf("   %-18s %d rows%n", t, n);
        }
        try (Statement s = gg.createStatement()) {
            for (String[] c : COUNTERS) {
                long max = 0;
                try (ResultSet r = s.executeQuery("SELECT MAX(" + c[2] + ") FROM " + c[1])) { if (r.next()) max = r.getLong(1); }
                s.execute("UPDATE id_seq SET next_id = " + (max + 1) + " WHERE name = '" + c[0] + "'");
            }
        }
        for (String t : TABLES) {
            long a = count(ase, t), g = count(gg, t);
            if (a != g) throw new IllegalStateException(t + ": Sybase has " + a + " rows, GridGain " + g);
        }
        System.out.println("gridgain synced from sybase");
    }

    static long count(Connection c, String table) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select count(*) from " + table)) { r.next(); return r.getLong(1); }
    }

    static long copy(Connection ase, Connection gg, String table, String query) throws SQLException {
        long rows = 0;
        try (Statement s = ase.createStatement(); ResultSet r = s.executeQuery(query)) {
            ResultSetMetaData m = r.getMetaData();
            int n = m.getColumnCount();
            StringJoiner names = new StringJoiner(", "), marks = new StringJoiner(", ");
            for (int i = 1; i <= n; i++) { names.add(m.getColumnName(i)); marks.add("?"); }
            try (PreparedStatement ps = gg.prepareStatement("INSERT INTO " + table + " (" + names + ") VALUES (" + marks + ")")) {
                int pending = 0;
                while (r.next()) {
                    for (int i = 1; i <= n; i++) {
                        Object v = r.getObject(i);
                        if (v == null) ps.setNull(i, Types.NULL); else ps.setObject(i, v);
                    }
                    ps.addBatch();
                    rows++;
                    if (++pending == 500) { ps.executeBatch(); pending = 0; }
                }
                if (pending > 0) ps.executeBatch();
            }
        }
        return rows;
    }
}
