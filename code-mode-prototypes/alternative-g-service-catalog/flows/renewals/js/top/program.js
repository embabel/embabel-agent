function main(input) {
  var ids = customerService.renewing();
  var result = [];
  var bestCount = null;
  var i, count;

  for (i = 0; i < ids.length; i++) {
    count = orderService.completed(ids[i]);
    if ((bestCount === null || count > bestCount) && pricingService.eligible(count)) {
      bestCount = count;
      result = [ids[i]];
    }
  }

  return {customerIds: result};
}
