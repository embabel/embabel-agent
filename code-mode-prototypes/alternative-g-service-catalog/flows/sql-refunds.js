function main(input) {
  var statement = "SELECT CAST(c.id AS TEXT) AS customer, SUM(r.cents) AS score FROM customers c JOIN orders o ON o.customer_id = c.id JOIN refunds r ON r.order_id = o.id WHERE c.region = :region AND o.state = 'PAID' GROUP BY c.id HAVING SUM(r.cents) >= :minimum ORDER BY score DESC, customer ASC LIMIT 10";
  return {rows: salesReports.sql(statement, 'west', 100)};
}