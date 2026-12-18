function main(input) {
  var due = renewals.due();
  var refs = [];
  var i, ref, change;
  for (i = 0; i < due.length; i++) {
    ref = due[i].ref;
    change = usage.change(ref);
    if (change < 0 && change <= -input.minimumDropPercent && incidents.open(ref) > 0) {
      refs.push(ref);
    }
  }
  return {refs: refs};
}
