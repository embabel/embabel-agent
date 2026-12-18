function main(input) {
  var customers = customerService.renewing();
  var receipts = [];
  var i, customerId, completedOrders;

  for (i = 0; i < customers.length; i++) {
    customerId = customers[i];
    completedOrders = orderService.completed(customerId);
    if (pricingService.eligible(completedOrders)) {
      receipts.push(pricingService.applyDiscount(customerId));
    }
  }

  return { receipts: receipts };
}
