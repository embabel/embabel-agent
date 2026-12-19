function main(input) {
  var sql = "WITH ol AS (SELECT o.customer_id AS cid, o.id AS oid, COALESCE((SELECT SUM(l.cents) FROM lines l WHERE l.order_id = o.id), 0) - COALESCE((SELECT SUM(r.cents) FROM refunds r WHERE r.order_id = o.id), 0) AS net FROM orders o WHERE o.state = 'PAID') SELECT c.id AS customer, CAST(SUM(ol.net) AS INTEGER) AS score FROM customers c JOIN ol ON ol.cid = c.id WHERE c.region = :region GROUP BY c.id HAVING SUM(ol.net) >= :minimum ORDER BY score DESC, c.id ASC LIMIT 10";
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
