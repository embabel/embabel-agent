function main(input) {
  var customerId = input.customerId;
  var cents = securedPricing.applyDiscount(customerId);
  return renewalLedger.post(customerId, cents);
}
