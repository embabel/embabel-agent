function main(input) {
  var caseFile = blackboard.caseFile();
  var tier = services.accountTier(caseFile.customerId);
  var status = tools.incident(caseFile.product);
  var severity = ai.classify(status);
  var instruction = knowledge.search(caseFile.product);
  var action = actions.list()[0];
  var agent = agents.list()[0];

  return {
    tier: tier,
    status: status,
    severity: severity,
    instruction: instruction,
    action: action,
    agent: agent
  };
}
