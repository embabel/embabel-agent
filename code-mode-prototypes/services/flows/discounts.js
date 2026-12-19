function main(input) {
  var customers = customerService.renewing();
  var customerIds = [];
  var i;
  var completedOrders;

  for (i = 0; i < customers.length; i++) {
    completedOrders = orderService.completed(customers[i]);
    if (pricingService.eligible(completedOrders)) {
      customerIds.push(customers[i]);
    }
  }

  return { customerIds: customerIds };
}
