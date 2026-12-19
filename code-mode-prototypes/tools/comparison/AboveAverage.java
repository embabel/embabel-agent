import com.embabel.agent.codemode.prototype.services.scenarios.Filter;
import com.embabel.agent.codemode.prototype.services.scenarios.Score;

import java.util.List;

/** Replay two independently authored first drafts. See sample-comparison.md for the shared question. */
public class AboveAverage {
    static final String SQL = """
        WITH spend AS (
          SELECT CAST(c.id AS TEXT) AS customer,
                 SUM(COALESCE((SELECT SUM(l.cents) FROM lines AS l WHERE l.order_id = o.id), 0)
                   - COALESCE((SELECT SUM(r.cents) FROM refunds AS r WHERE r.order_id = o.id), 0)) AS score
          FROM customers AS c
          JOIN orders AS o ON o.customer_id = c.id
          WHERE c.region = :region AND o.state = 'PAID'
          GROUP BY c.id
        )
        SELECT customer, score
        FROM spend
        WHERE score > (SELECT AVG(score) FROM spend)
          AND score >= :minimum
        ORDER BY score DESC, customer ASC
        LIMIT 10""";
    static final String JS = """
        function main(input) {
          var statement =
            "WITH spending AS (" +
            " SELECT CAST(c.id AS TEXT) AS customer," +
            " SUM(COALESCE((SELECT SUM(l.cents) FROM lines l WHERE l.order_id = o.id), 0)" +
            " - COALESCE((SELECT SUM(r.cents) FROM refunds r WHERE r.order_id = o.id), 0)) AS score" +
            " FROM customers c JOIN orders o ON o.customer_id = c.id" +
            " WHERE c.region = :region AND o.state = 'PAID'" +
            " GROUP BY c.id" +
            ") SELECT customer, score FROM spending" +
            " WHERE score > (SELECT AVG(score) FROM spending)" +
            " AND score >= :minimum" +
            " ORDER BY score DESC, customer ASC LIMIT 10";
          return {rows: salesReports.sql(statement, input.region, input.minimum)};
        }""";

    public static void main(String[] args) {
        var probe = new SqlComparisonProbe();
        var above = List.of(new Score("C17", 1000), new Score("C24", 1000));
        // At 900, filtering before averaging would discard C39 and leave both leaders equal to the mean.
        for (int minimum : new int[]{600, 900, 1000}) {
            probe.compareDrafts(JS, SQL, new Filter("west", minimum), above);
        }
        probe.compareDrafts(JS, SQL, new Filter("west", 1001), List.of());
        probe.compareDrafts(JS, SQL, new Filter("east", 900), List.of());
    }
}
