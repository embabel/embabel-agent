function main(input) {
  var balance = payoutLedger.available()
  if (balance < input.cents) {
    return { east: 0, west: 0 }
  }

  var east = Math.floor((input.cents * input.eastPercent + 50) / 100)
  var west = input.cents - east

  payoutLedger.post('pool', -input.cents)
  if (east > 0) {
    payoutLedger.post('east', east)
  }
  if (west > 0) {
    payoutLedger.post('west', west)
  }

  return { east: east, west: west }
}
