(ns tools.agents.schema
  "Zero-dependency JSON Schema constructors for tool inputs and outputs.
   Every result is ordinary wire data: string-keyed maps, usable anywhere
   a hand-written schema is accepted. No validation or inference is done.

   Property names and required names accept strings or keywords (via name).
   Two keys of one map with the same name, such as \"a\" and :a, throw
   {:type :tools.agents.schema/duplicate-property :property name}, in the
   properties of an object as in the opts of any builder.
   Trailing opts maps merge verbatim OVER generated fields; use wire keys
   such as \"description\", \"enum\", \"default\", \"minimum\", \"maximum\",
   \"title\" and arbitrary \"x-*\" annotations. Raw child schemas pass through
   untouched, including boolean schemas and reference/composition maps."
  (:refer-clojure :exclude [boolean]))

;; Design panel (#45), following anthropic's content-block constructors:
;; - Hiccup/Malli-style tagged vectors: compact, but require a second grammar
;;   and conversion step before callers can inspect or override wire data.
;; - Plain builders (Zod's composable constructors, without schema objects):
;;   simple, portable, consistent with this repo, and compose with raw maps.
;; - Plain-data normalizer/spec-tools-style derivation: adds rules about
;;   inference and keyword translation, obscuring the actual wire schema.
;; - Macro templating: adds a compiler/SCI surface for no gain over functions.
;; Choose builders; opts remain verbatim, required stays explicit (defaults
;; do not imply optionality), and there is no closed-object policy. Objects
;; nest via properties, keeping MCP's x-mcp-header annotations reachable.

(defn- key-name [k] (if (or (keyword? k) (symbol? k)) (name k) k))

(defn- distinct-names
  "pairs, a map or a sequence of [key value], unless two keys have the same
   name: one of them would be lost."
  [pairs]
  (let [names (map (fn [[k]] (key-name k)) pairs)]
    (when-not (= (count names) (count (set names)))
      (let [property (some (fn [[n times]] (when (< 1 times) n)) (frequencies names))]
        (throw (ex-info (str "tools.agents.schema: two properties have the name " (pr-str property))
                        {:type ::duplicate-property :property property}))))
    pairs))

(defn- with-opts [schema opts] (distinct-names (merge schema opts)))

(defn string
  "A string schema, optionally merged with wire-keyed opts."
  ([] {"type" "string"})
  ([opts] (with-opts (string) opts)))

(defn number
  "A number schema, optionally merged with wire-keyed opts."
  ([] {"type" "number"})
  ([opts] (with-opts (number) opts)))

(defn integer
  "An integer schema, optionally merged with wire-keyed opts."
  ([] {"type" "integer"})
  ([opts] (with-opts (integer) opts)))

(defn boolean
  "A boolean schema, optionally merged with wire-keyed opts."
  ([] {"type" "boolean"})
  ([opts] (with-opts (boolean) opts)))

(defn enum
  "An untyped enum schema. Values are preserved; opts can add a type.
   Typed enums can also use (string {\"enum\" [...]}) or another builder."
  ([values] {"enum" (vec values)})
  ([values opts] (with-opts (enum values) opts)))

(defn array
  "An array schema whose items schema passes through verbatim."
  ([items] {"type" "array" "items" items})
  ([items opts] (with-opts (array items) opts)))

(defn object
  "An object schema. No args emits an empty properties map. properties is a
   map of name to schema, or a sequence of [name schema] pairs. Child schemas
   pass through verbatim; property/required names are encoded with name.
   Omitted or nil required emits no required field; [] emits an empty one.
   For opts without required, use (object properties nil opts). Opts may
   override any generated field, including properties and required."
  ([] (object {}))
  ([properties] (object properties nil))
  ([properties required] (object properties required nil))
  ([properties required opts]
   (with-opts (cond-> {"type" "object"
                       "properties" (into {} (map (fn [[k v]] [(name k) v])) (distinct-names properties))}
                (some? required) (assoc "required" (mapv name required)))
     opts)))
