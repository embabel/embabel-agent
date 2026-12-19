function main(input) {
  var cents = securedPricing.applyDiscount('C41');
  return renewalLedger.post('C41', cents);
}
