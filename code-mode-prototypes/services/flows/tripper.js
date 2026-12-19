function main(input) {
  var venues = venueService.nearby();
  var result = { stepFree: [], unverified: [] };
  var i, venue, status;

  venues.sort(function (a, b) {
    return a.minutes - b.minutes;
  });

  for (i = 0; i < venues.length; i++) {
    venue = venues[i];
    if (venue.minutes > input.maxMinutes) {
      break;
    }
    status = accessService.stepFree(venue.id);
    if (status === 'YES') {
      result.stepFree.push(venue.id);
    } else if (status === 'UNKNOWN') {
      result.unverified.push(venue.id);
    }
  }

  return result;
}
