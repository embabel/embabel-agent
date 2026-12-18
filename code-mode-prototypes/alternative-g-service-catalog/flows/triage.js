function main(input) {
  var caseFile = blackboard.caseFile();
  return {
    tier: services.accountTier(caseFile.customerId),
    status: tools.incident(caseFile.product),
    actions: actions.list(),
    agents: agents.list()
  };
}
