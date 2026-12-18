function main(input) {
  var cents = input.cents
  var available = payoutLedger.available()
  var east, west

  if (available < cents) {
    return { east: 0, west: 0 }
  }

  east = Math.floor((cents * input.eastPercent + 50) / 100)
  west = cents - east

  payoutLedger.post('pool', -cents)
  if (east > 0) {
    payoutLedger.post('east', east)
  }
  if (west > 0) {
    payoutLedger.post('west', west)
  }

  return { east: east, west: west }
}
