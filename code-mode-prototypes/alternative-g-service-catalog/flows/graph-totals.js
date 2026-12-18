function main(input) {
  var statement = "MATCH (c:Customer {region: $region})-[:PLACED]->(o:Order {state: 'PAID'}) WITH c, sum(o.cents) AS score WHERE score >= $minimum RETURN c.id AS customer, score ORDER BY score DESC, customer ASC LIMIT 10";
  return {rows: orderGraph.cypher(statement, input.region, input.minimum)};
}