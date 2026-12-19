function main(input) {
  var statement =
    "WITH line_totals AS (" +
    " SELECT order_id, SUM(cents) AS total FROM lines GROUP BY order_id" +
    "), refund_totals AS (" +
    " SELECT order_id, SUM(cents) AS total FROM refunds GROUP BY order_id" +
    "), scores AS (" +
    " SELECT c.id AS customer," +
    " SUM(COALESCE(l.total, 0) - COALESCE(r.total, 0)) AS score" +
    " FROM customers c" +
    " JOIN orders o ON o.customer_id = c.id" +
    " LEFT JOIN line_totals l ON l.order_id = o.id" +
    " LEFT JOIN refund_totals r ON r.order_id = o.id" +
    " WHERE c.region = :region AND o.state = 'PAID'" +
    " GROUP BY c.id" +
    " HAVING SUM(COALESCE(l.total, 0) - COALESCE(r.total, 0)) >= :minimum" +
    "), ranked AS (" +
    " SELECT customer, score, DENSE_RANK() OVER (ORDER BY score DESC) AS spending_rank" +
    " FROM scores" +
    ")" +
    " SELECT customer, score FROM ranked" +
    " WHERE spending_rank = 1" +
    " ORDER BY score DESC, customer ASC LIMIT 10";
  return {rows: salesReports.sql(statement, input.region, input.minimum)};
}