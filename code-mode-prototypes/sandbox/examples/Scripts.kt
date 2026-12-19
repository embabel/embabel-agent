package com.embabel.agent.codemode.prototype.sandbox.examples

/** Fixed author responses for offline tests. The child evaluates these sources exactly as supplied. */
object Scripts {
    @JvmField
    val RANKING = """
        function main(input, host) {
            var rows = [], unknown = [], labels = {};
            for (var i = 0; i < input.interests.length; i++) {
                var reply = host.call("places.search", {category:input.interests[i]});
                if (reply.kind === "ok") rows = rows.concat(reply.value);
            }
            rows.forEach(function(row) {
                if (row.ambience === null) unknown.push(row.ref);
            });
            if (unknown.length) {
                var result = host.call("model.classifyAmbience", {refs:unknown.slice(0,4)});
                if (result.kind === "ok") labels = result.value;
            }
            var quiet = rows.filter(function(row) {
                return (row.ambience || labels[row.ref]) === "quiet";
            });
            quiet.sort(function(a,b) { return a.metres - b.metres; });
            return {refs:quiet.slice(0,input.maxPlaces).map(function(row) { return row.ref; })};
        }
    """.trimIndent()

    @JvmField
    val ACCESS = """
        function main(input, host) {
            input.refs.forEach(function(ref) { host.call("records.read", {ref:ref}); });
        }
    """.trimIndent()

    @JvmField
    val SCORING = """
        function main(input, host) {
            var scores = {};
            input.rows.forEach(function(r) {
                scores[r.id] = r.walkMinutes * input.walk + r.price * input.price;
            });
            return scores;
        }
    """.trimIndent()
}
