(ns tools.agents.anthropic.nested
  "Walks nested data without recursion, for the sibling namespaces: whatever
   tools.agents.json reads, 1,000 levels, is converted and shown on a thread
   with the default stack too, on both runtimes. Not part of the public API.")

(defn walk
  "The one traversal. (open x) says what x is: nil for a value that stays as it
   is, else [parts build]. Each of parts is walked in turn, depth first, and
   (build results) with the vector of their results takes the place of x. A
   part may be anything open understands, also a value with its context."
  [open x]
  (loop [x x, stack ()] ; of [parts left, results, build], one for each open x
    (let [[parts build] (open x)]
      (if (seq parts)
        (recur (first parts) (conj stack [(rest parts) [] build]))
        (let [[more? x stack]
              (loop [result (if build (build []) x), stack stack]
                (if-let [[parts results build] (first stack)]
                  (let [results (conj results result)]
                    (if (seq parts)
                      [true (first parts) (conj (rest stack) [(rest parts) results build])]
                      (recur (build results) (rest stack))))
                  [false result nil]))]
          (if more? (recur x stack) x))))))

(defn print-to
  "The text of x: (pieces x) is what x consists of, each a String or something
   to take apart in the same way. Takes nothing apart any more once the text is
   longer than limit characters, so a caller that cuts it there loses nothing."
  [pieces limit x]
  (let [out (StringBuilder.)]
    (walk (fn [x]
            (cond
              (string? x)               (do (.append out ^String x) nil)
              (<= (.length out) limit) [(pieces x) (constantly nil)]))
          x)
    (str out)))

(defn- clojure-pieces [[v]]
  (cond
    (map? v)        (concat ["{"] (rest (mapcat (fn [[k v]] [", " [k] " " [v]]) v)) ["}"])
    (vector? v)     (concat ["["] (rest (mapcat (fn [v] [" " [v]]) v)) ["]"])
    (sequential? v) (concat ["("] (rest (mapcat (fn [v] [" " [v]]) v)) [")"])
    :else           [(pr-str v)]))

(defn text
  "v as `str` shows it: a String unchanged, nil as \"\"."
  [v]
  (cond
    (string? v) v
    (coll? v)   (print-to clojure-pieces Long/MAX_VALUE [v])
    :else       (str v)))

(def ^:private max-quoted-chars 1000)

(defn quoted
  "v as `pr-str` shows it, cut to 1,000 characters, to be quoted in an error."
  [v]
  (let [s (print-to clojure-pieces max-quoted-chars [v])]
    (if (> (count s) max-quoted-chars) (str (subs s 0 max-quoted-chars) "...") s)))
