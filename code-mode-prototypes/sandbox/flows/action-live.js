function main(input, host) {
  var categories = [];
  var places = [];
  var pending = [];
  var refs = [];
  var i, j, category, reply, place, existing, temp, labels;

  for (i = 0; i < input.interests.length && categories.length < 3; i++) {
    category = input.interests[i];
    if (categories.indexOf(category) !== -1) {
      continue;
    }
    categories.push(category);
    reply = host.call('places.search', {category: category});
    if (reply.kind !== 'ok') {
      continue;
    }

    for (j = 0; j < reply.value.length; j++) {
      place = reply.value[j];
      existing = null;
      for (var k = 0; k < places.length; k++) {
        if (places[k].ref === place.ref) {
          existing = places[k];
          break;
        }
      }
      if (existing === null) {
        places.push({
          ref: place.ref,
          metres: place.metres,
          ambience: place.ambience
        });
      } else {
        if (place.metres < existing.metres) {
          existing.metres = place.metres;
        }
        if (existing.ambience === null || place.ambience === 'busy') {
          existing.ambience = place.ambience;
        }
      }
    }
  }

  for (i = 1; i < places.length; i++) {
    temp = places[i];
    j = i;
    while (j > 0 && places[j - 1].metres > temp.metres) {
      places[j] = places[j - 1];
      j--;
    }
    places[j] = temp;
  }

  for (i = 0; i < places.length && pending.length < 4; i++) {
    if (places[i].ambience === null) {
      pending.push(places[i].ref);
    }
  }

  if (pending.length > 0) {
    reply = host.call('model.classifyAmbience', {refs: pending});
    if (reply.kind === 'ok') {
      labels = reply.value;
      for (i = 0; i < places.length; i++) {
        place = places[i];
        if (place.ambience === null &&
            pending.indexOf(place.ref) !== -1 &&
            Object.prototype.hasOwnProperty.call(labels, place.ref)) {
          place.ambience = labels[place.ref];
        }
      }
    }
  }

  for (i = 0; i < places.length && refs.length < input.maxPlaces; i++) {
    if (places[i].ambience === 'quiet') {
      refs.push(places[i].ref);
    }
  }

  return {refs: refs};
}
