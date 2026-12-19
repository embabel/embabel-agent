function main(input) {
  var sql = "SELECT c.id AS customer, " +
    "SUM(COALESCE(l.t,0) - COALESCE(r.t,0)) AS score " +
    "FROM customers c " +
    "JOIN orders o ON o.customer_id = c.id AND o.state = 'PAID' " +
    "LEFT JOIN (SELECT order_id, SUM(cents) AS t FROM lines GROUP BY order_id) l ON l.order_id = o.id " +
    "LEFT JOIN (SELECT order_id, SUM(cents) AS t FROM refunds GROUP BY order_id) r ON r.order_id = o.id " +
    "WHERE c.region = :region " +
    "GROUP BY c.id " +
    "HAVING SUM(COALESCE(l.t,0) - COALESCE(r.t,0)) >= :minimum " +
    "ORDER BY score DESC, c.id ASC " +
    "LIMIT 10";
  var res = salesReports.sql(sql, "west", 600);
  var rows = [];
  for (var i = 0; i < res.length; i++) {
    var c = res[i].customer;
    var s = res[i].score;
    var route;
    if (s >= 900 && incidentDesk.active(c)) {
      route = supportTeam.owner(c);
    } else {
      route = offerDesk.quote(c);
    }
    rows.push({customer: c, score: s, route: route});
  }
  return {rows: rows};
}
