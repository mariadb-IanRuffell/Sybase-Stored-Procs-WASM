import java.sql.*;

/**
 * Shows EXECUTE_JOB as a table function: runs sp_customer_360 and queries its result sets with ordinary SQL (filter, aggregate, join).
 * Needs the cluster built with the patch and the Customer 360 tables (run_customer360.sh with GG_CLUSTER=1).
 */
public class ExecuteTable {
    static String env(String k, String d) { String v = System.getenv(k); return v == null ? d : v; }

    static void show(Statement s, String title, String sql) throws SQLException {
        System.out.println("-- " + title + "\n" + sql);
        try (ResultSet r = s.executeQuery(sql)) {
            ResultSetMetaData m = r.getMetaData();
            StringBuilder h = new StringBuilder();
            for (int i = 1; i <= m.getColumnCount(); i++) h.append(m.getColumnName(i)).append('(').append(m.getColumnTypeName(i)).append(")  ");
            System.out.println(h);
            while (r.next()) {
                StringBuilder b = new StringBuilder();
                for (int i = 1; i <= m.getColumnCount(); i++) b.append(r.getObject(i)).append("  ");
                System.out.println(b);
            }
        }
        System.out.println();
    }

    public static void main(String[] a) throws Exception {
        String addrs = env("GG_ADDRS", "127.0.0.1:10800,127.0.0.1:10801,127.0.0.1:10802");
        String call = "EXECUTE_JOB('example.sybase.SybaseWasmJob', 'sybase-wasm-example:latest', "
                + "'{\"procedure\":\"sp_customer_360\",\"parameters\":{\"customer_id\":1}}', %s, %d)";
        try (Connection c = DriverManager.getConnection(env("GG_JDBC", "jdbc:ignite:thin://" + addrs)); Statement s = c.createStatement()) {
            String orders = "TABLE(" + String.format(call, "'order_id INT, order_date TIMESTAMP, status VARCHAR, channel VARCHAR, "
                    + "total_amount DECIMAL(12,2), currency VARCHAR'", 3) + ")";
            String cats = "TABLE(" + String.format(call, "'category VARCHAR, spend DECIMAL(14,2), qty INT'", 4) + ")";
            show(s, "result set 3 as rows, filtered and sorted", "SELECT order_id, status, total_amount FROM " + orders
                    + " WHERE total_amount > 0 ORDER BY total_amount DESC");
            show(s, "aggregate over result set 3", "SELECT channel, COUNT(*) orders, SUM(total_amount) total FROM " + orders + " GROUP BY channel");
            show(s, "result set 4 joined to a real table", "SELECT c.category, c.spend, COUNT(p.product_id) products_in_category FROM " + cats
                    + " c LEFT JOIN product p ON p.category = c.category GROUP BY c.category, c.spend ORDER BY c.spend DESC");
        }
    }
}
