function main(input) {
  var ids = customerService.renewing();
  var counts = [];
  var customerIds = [];
  var i;

  for (i = 0; i < ids.length; i++) {
    counts.push(orderService.completed(ids[i]));
  }

  var sorted = counts.slice().sort(function (a, b) {
    return a - b;
  });
  var mid = Math.floor(sorted.length / 2);
  var median = sorted.length % 2
    ? sorted[mid]
    : (sorted[mid - 1] + sorted[mid]) / 2;

  for (i = 0; i < ids.length; i++) {
    if (counts[i] < median) {
      customerIds.push(ids[i]);
    }
  }

  return { customerIds: customerIds };
}
