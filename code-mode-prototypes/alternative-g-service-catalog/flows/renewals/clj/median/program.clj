(let [customers (mapv (fn [id] [id (completed id)]) (renewing))
      n (count customers)]
  (if (zero? n)
    []
    (let [middle (nth (sort (map second customers)) (quot n 2))]
      (mapv first (filter (fn [[id orders]] (< orders middle)) customers)))))
