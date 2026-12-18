function main(input) {
  var due = renewals.due()
  var refs = []
  var i, ref
  for (i = 0; i < due.length; i++) {
    ref = due[i].ref
    if (usage.change(ref) <= -input.minimumDropPercent && incidents.open(ref) > 0) {
      refs.push(ref)
    }
  }
  return {refs: refs}
}
