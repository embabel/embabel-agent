function main(input) {
  var sql = "SELECT c.id AS customer, " +
    "(SELECT COALESCE(SUM(l.cents),0) FROM lines l JOIN orders o ON o.id = l.order_id WHERE o.customer_id = c.id AND o.state = 'PAID') - " +
    "(SELECT COALESCE(SUM(r.cents),0) FROM refunds r JOIN orders o ON o.id = r.order_id WHERE o.customer_id = c.id AND o.state = 'PAID') AS score " +
    "FROM customers c WHERE c.region = :region " +
    "AND EXISTS (SELECT 1 FROM orders o WHERE o.customer_id = c.id AND o.state = 'PAID') " +
    "AND score >= :minimum " +
    "ORDER BY score DESC, c.id ASC LIMIT 10";
  var res = salesReports.sql(sql, "west", 600);
  var rows = [];
  for (var i = 0; i < res.length; i++) {
    var cust = res[i].customer;
    var score = res[i].score;
    var route;
    if (score >= 900 && incidentDesk.active(cust)) {
      route = supportTeam.owner(cust);
    } else {
      route = offerDesk.quote(cust);
    }
    rows.push({customer: cust, score: score, route: route});
  }
  return {rows: rows};
}
