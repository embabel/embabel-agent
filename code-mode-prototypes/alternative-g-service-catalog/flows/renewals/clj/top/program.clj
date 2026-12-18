(let [best (reduce (fn [best id]
                     (let [n (completed id)]
                       (if (and (eligible n)
                                (or (nil? best) (> n (second best))))
                         [id n]
                         best)))
                   nil
                   (renewing))]
  (if best [(first best)] []))
