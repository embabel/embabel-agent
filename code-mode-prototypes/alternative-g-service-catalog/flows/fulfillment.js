function main(input) {
  var holdId = stockService.hold(input.orderId)
  return carrierService.book(input.orderId, holdId)
}
