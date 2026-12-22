(ns meta-source.index
  "The static view of a project's sources, read from its files without
   loading any code: the entries in its EDN files, with the line each key is
   written on; the registries its libraries declare, read by packs (specs and
   malli schemas, Pathom resolvers, integrant systems, a project's own); and
   the vars that carry its meta key (^{:meta-source/id ...}), with what each
   var calls and which qualified keywords it mentions, as clj-kondo reads
   them. What several sources say about one id is merged (meta-source.merge).

   It answers where an entity is defined and implemented, what refers to it,
   who produces and consumes a data key, and where the code and the sources
   disagree. `build` reuses a cache of the code analysis and re-analyses only
   the source files whose modification time changed, so every call sees the
   working tree as it is, edits included.

   Runs under babashka (clj-kondo as a pod) and on the JVM (clj-kondo on the
   classpath)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [meta-source.merge :as merge]
            [meta-source.read :as read]
            [meta-source.rules :as rules])
  (:import (java.io File)))

(def ^:private bb? (some? (System/getProperty "babashka.version")))

(def cache-version 9)

(def default-id-key
  "The meta key a plain var carries to say which id it implements. A
   project can choose another: :id-key in meta-source.edn."
  :meta-source/id)

;; =============================================================================
;; Files
;; =============================================================================

(defn- canonical [f] (.getCanonicalPath (io/file f)))

(defn- under [root d]
  (let [f (io/file d)] (if (.isAbsolute f) f (io/file root d))))

(defn- hidden?
  "Dotfiles and dot-directories (.lsp, .clj-kondo, Emacs lock files .#x) and
   Emacs auto-save files (#x#): never sources."
  [^File f]
  (let [n (.getName f)] (or (str/starts-with? n ".") (str/starts-with? n "#"))))

(defn- files-under [root dirs exts]
  (sort (for [d dirs
              :let [top (under root d)]
              ^File f (tree-seq #(and (.isDirectory ^File %) (or (= % top) (not (hidden? %))))
                                #(seq (.listFiles ^File %))
                                top)
              :when (and (.isFile f) (not (hidden? f)) (some #(str/ends-with? (.getName f) %) exts))]
          (canonical f))))

(defn- relative [root path]
  (let [r (str (canonical root) "/")]
    (if (str/starts-with? path r) (subs path (count r)) path)))

;; =============================================================================
;; What the index doesn't cover
;; =============================================================================

(def ^:private other-languages
  "Source files the index doesn't read, by extension: meta-source reads
   Clojure (.clj, .cljc, .cljs) and EDN."
  {".kt" "Kotlin" ".kts" "Kotlin" ".java" "Java" ".scala" "Scala" ".groovy" "Groovy"
   ".ts" "TypeScript" ".tsx" "TypeScript" ".js" "JavaScript" ".jsx" "JavaScript"
   ".mjs" "JavaScript" ".cjs" "JavaScript" ".py" "Python" ".go" "Go" ".rb" "Ruby"
   ".rs" "Rust" ".cs" "C#" ".swift" "Swift" ".php" "PHP"})

(def ^:private not-source-dirs
  "Directories that hold dependencies or build output, not the project's code."
  #{"node_modules" "target" "build" "dist" "out"})

(defn- other-sources
  "{language [path ...]}: the project's source files in languages the index
   doesn't read, anywhere under root, paths relative to it."
  [root]
  (let [top (io/file root)]
    (->> (tree-seq #(and (.isDirectory ^File %)
                         (or (= % top) (not (or (hidden? %) (not-source-dirs (.getName ^File %))))))
                   #(seq (.listFiles ^File %))
                   top)
         (keep (fn [^File f]
                 (when (and (.isFile f) (not (hidden? f)))
                   (let [n (.getName f) dot (str/last-index-of n ".")]
                     (when-let [lang (and dot (other-languages (subs n dot)))]
                       [lang (relative root (canonical f))])))))
         (reduce (fn [m [lang path]] (update m lang (fnil conj []) path)) {})
         (into (sorted-map) (map (fn [[k v]] [k (vec (sort v))]))))))

(def ^:private no-pack-libraries
  "Libraries that declare a system's structure and that no meta-source pack
   reads: a project calling them has that structure outside the index. A
   pack that does read one names its namespaces in :pack/covers."
  [{:library "Pedestal" :holds "routes and interceptors"
    :nses #{'io.pedestal.http 'io.pedestal.http.route 'io.pedestal.interceptor 'io.pedestal.connector}}
   {:library "Compojure" :holds "routes" :nses #{'compojure.core}}
   {:library "bidi" :holds "routes" :nses #{'bidi.bidi 'bidi.ring}}
   {:library "Ataraxy" :holds "routes" :nses #{'ataraxy.core}}
   {:library "Component" :holds "a system of components" :nses #{'com.stuartsierra.component}}
   {:library "mount" :holds "states" :nses #{'mount.core}}
   {:library "donut.system" :holds "a system" :nses #{'donut.system}}
   {:library "clip" :holds "a system" :nses #{'juxt.clip.core}}])

;; =============================================================================
;; Registry files
;; =============================================================================

(defn read-registry-file
  "{dev-id {:entry entry :file path :line n}} for one EDN registry file."
  [path]
  (let [entries (read/keyed-lines (slurp path))]
    (when (nil? entries)
      (throw (ex-info "A registry file must hold a map of dev-id to entry" {:file path})))
    (into {} (for [[id entry line] entries]
               [id {:entry entry :file path :line line}]))))

;; =============================================================================
;; Reading forms in code
;; =============================================================================

(defn- resolver
  "A reader resolver for a file: ::name resolves to the file's namespace,
   ::alias/name to the namespace it aliases (the alias itself when the ns
   form names none), as Clojure's reader would, without creating or
   touching any namespace. Strings and comments are the reader's to skip."
  [own-ns aliases]
  (reify clojure.lang.LispReader$Resolver
    (currentNS [_] (symbol own-ns))
    (resolveClass [_ sym] sym)
    (resolveAlias [_ sym] (symbol (get aliases (str sym) (str sym))))
    (resolveVar [_ sym] sym)))

(defn- read-with
  "The next form of `reader`, with `resolver`'s namespaces and `read-opts`
   (the schema pack reads .cljc reader conditionals as :clj)."
  [reader resolver read-opts]
  (binding [*read-eval* false
            *default-data-reader-fn* tagged-literal
            *reader-resolver* resolver]
    (if read-opts (read read-opts reader) (read reader))))

(defn- source-text
  "A file's text, read once, with where each line starts: {:text :starts}."
  [lines]
  {:text (str/join "\n" lines)
   :starts (vec (reductions + 0 (map #(inc (count %)) lines)))})

(defn- call-at
  "The form that starts with the `(` just before the symbol at `row`/`col`
   (1-based), :unreadable when it can't be read as data, nil when the symbol
   isn't at the head of a call. It is read from there in the file's text,
   read once (`src`, source-text), with the file's namespace and aliases
   resolving its ::keywords."
  [lines src row col resolver read-opts]
  (let [line (nth lines (dec row) nil)]
    (when (and line (>= col 2) (= \( (nth line (- col 2) nil)))
      (try (let [r (java.io.StringReader. (:text src))]
             (.skip r (+ (nth (:starts src) (dec row)) (- col 2)))
             (read-with (java.io.PushbackReader. r) resolver read-opts))
           (catch Exception _ :unreadable)))))

;; =============================================================================
;; Packs
;; =============================================================================
;;
;; A pack reads one library's own registry, in place: clojure.spec and malli
;; (meta-source.pack.schema), Pathom (meta-source.pack.pathom), or a
;; project's own, named by its qualified symbol under :packs. A pack is a map;
;; only :pack/find and :pack/read are required.
;;
;;   :pack/id               a keyword naming it
;;   :pack/config-keys      the :packs keys that enable a built-in pack
;;   :pack/kinds            the :kind of the sources it gives (one pack per kind)
;;   :pack/vocabulary       the key namespaces its entries use
;;   :pack/vocabulary-of    (fn [entries]) → more of them, derived from what
;;                          was read ({id entry}): atlas's, the namespaces its
;;                          ontologies own
;;   :pack/data-keys?       true when its entities are data keys (schemas)
;;   :pack/describes?       true when it describes what other packs declare
;;                          (atlas's registry, under an integrant component's
;;                          key): sharing their ids is no :id-in-several-packs,
;;                          and their source is the id's primary definition
;;   :pack/depicts?         true when it is a picture of the system (an
;;                          architecture model): never an id's primary
;;                          definition while anything else defines it
;;   :pack/dataflow         {:consumes [k ...] :produces [k ...]}: entry keys
;;                          that list data keys
;;   :pack/dataflow-of      (fn [entries]) → the same, derived from what was
;;                          read ({id entry}): atlas's ontologies declare
;;                          their context and response keys
;;   :pack/relations        {prop {:verb v}}: what an entry key's ids are to
;;                          the entity: :depends (its :deps, what :reaches
;;                          follows), :consumes or :produces (its dataflow:
;;                          :pack/dataflow says the same), or a qualified
;;                          verb of the pack's own, a relation rules follow
;;                          by name ({:verb v :depends true}: a dependency
;;                          too). A key no source gives a verb is untyped:
;;                          what it names is a dependency
;;   :pack/relations-of     (fn [entries]) → the same, derived from what was
;;                          read: atlas's type-refs. A prop may have several,
;;                          [{:verb v :source s} ...], each from where the
;;                          pack read it (a type-ref's id): two that disagree
;;                          are a :conflicting-relations error naming each,
;;                          never one picked
;;   :pack/untyped          :relation: a key of the pack's vocabulary that no
;;                          source gives a verb is a relation by its own name,
;;                          not a dependency (atlas draws no edge from a key
;;                          its ontologies don't declare). Other packs' keys
;;                          and the project's own stay dependencies
;;   :pack/find             (fn [analysis opts]) → sites, each {:filename :row
;;                          :name-row :name-col ...} found in clj-kondo's
;;                          analysis (a site inside a (comment ...) block
;;                          is dropped: REPL scratch); name-row/name-col is the symbol right
;;                          after the form's opening paren, which form-at
;;                          reads; a site with none is read once as itself
;;   :pack/read             (fn [sites file opts]) → [{:row :kind :dev-id
;;                          :entry} or {:row :kind :skipped reason}] for one
;;                          file's sites (a skipped one with :pattern rule-id
;;                          breaks that rule of the pack's pattern, reported
;;                          as :off-pattern when the project asks); file is {:form-at (fn [row col])
;;                          :read (fn [text]) :find-row (fn [text row])
;;                          :own-ns :aliases}, form-at reading
;;                          the form at a position as data, read reading text
;;                          with the file's ::keywords resolved. A result
;;                          with :refers true is a place that refers to the
;;                          id (a dispatch): never its primary definition.
;;                          One with :var ns/name says that var implements
;;                          the id, as the meta key does (an s/fdef's)
;;   :pack/schema-call?     (fn [call opts]) → true when a call (clj-kondo's
;;                          var usage: :to its ns, :name) names a schema
;;                          rather than reads a key: (s/valid? ::order x)
;;   :pack/messages         {problem (fn [p id ks])} → the line a problem
;;                          of its checks shows in the editor and in check
;;                          --brief (meta-source.hover/message); id and ks
;;                          are the problem's dev-id and keys as written
;;   :pack/checks           (fn [view]) → problems; view is {:entities
;;                          :of-kinds :data-key? :loc :flow :opts
;;                          :var-defined? :namespaces :not-read :skipped :impl
;;                          :linked-by}:
;;                          var-defined? true or
;;                          false for a qualified symbol in a namespace the
;;                          analysis read, nil for one it didn't; namespaces,
;;                          the names (strings) of those it read; not-read,
;;                          how many forms of a kind couldn't be read; skipped,
;;                          those results of a kind (data files' too), as the
;;                          pack gave them, with :file relative; impl,
;;                          where the var implementing an id is, or nil;
;;                          linked-by, the pack whose :pack/id-key linked it
;;   :pack/inline-data-keys (fn [entities]) → data keys its entities define
;;                          inline, with no entity of their own
;;   :pack/shape            (fn [entry kind]) → a data key's shape, as text
;;   :pack/members          (fn [entry]) → the data keys a schema is made of
;;   :pack/describe         (fn [entry]) → one line for an editor, or nil
;;   :pack/not-references   #{prop ...}: props of its entries that name ids
;;                          only as a lookup (what another prop refers to)
;;   :pack/names            (fn [entities opts]) → {name #{id ...}}: names its
;;                          library resolves to entities that have another id
;;                          (a key a component derives from), #{} for one it
;;                          resolves to something not read; what a rule's
;;                          :resolves accepts besides an entity's id
;;   :pack/hands            (fn [entry]) → {callee [id ...] or :unknown}:
;;                          what the entity's code hands each fn it calls
;;                          (callee "ns/name" or a bare name, "*" for any
;;                          other), {} for nothing, nil when not known
;;   :pack/inexact          {reason {:pattern rule-id :lost "..."}}: how it
;;                          names an edge that isn't exact (edges: :inexact/
;;                          hands-unknown, config-outside-builds,
;;                          inline-uses-config, holder-wraps) when its entities
;;                          are involved, the rule of its pattern broken and
;;                          what is lost; reported as :off-pattern
;;   :pack/merge            {key :union|:each}: keys whose sets it unions across
;;                          sources (a set of tags), and keys saying where an
;;                          id is declared (a route's router), whose values it
;;                          collects into a set, one per declaration; others
;;                          conflict
;;   :pack/covers           #{ns ...}: library namespaces whose structure the
;;                          pack reads, so the index doesn't report them as
;;                          :not-covered (a project's own Pedestal pack)
;;   :pack/data-files       (fn [opts]) → paths under the root, files or
;;                          directories of .edn, that the pack reads as data
;;   :pack/read-data        (fn [files opts]) → results as :pack/read gives,
;;                          each with its :file; files is [{:file :path :text}],
;;                          all of them at once, so a key several files define
;;                          can be one result (meta-source.read/keyed-lines
;;                          reads them with each key's line). A result may
;;                          instead be a finding, {:row :kind :problem
;;                          :severity ...}: what the library rejects on load
;;   :pack/derive          (fn [entities opts]) → {id {key value}}: facts it
;;                          derives from what every pack read, entities being
;;                          {id {:entry merged-entry :kinds #{source-kind}}}
;;                          (atlas's: a route is an :atlas/interface-endpoint).
;;                          A fact fills a key the entry lacks, never one a
;;                          source gave; `where` lists it with :derived-by
;;   :pack/runtime-fill     (fn [entry runtime]) → entry with what static reading
;;                          couldn't read taken from the running process's entry
;;   :pack/id-key           its library's meta key linking a var to an id
;;                          (atlas's :atlas.source/id), read as :id-key is: a
;;                          var it links with no source is the pack's to
;;                          report, not :binding-only
;;   :pack/var-meta         meta keys whose values clj-kondo's analysis gives on
;;                          each var definition (:meta), for :pack/find
;;   :pack/kondo-config     clj-kondo config the analysis adds ({:lint-as ...}),
;;                          as the library's own exported config would
;;   :pack/runtime-kinds    the source kinds its snapshot is compared with,
;;                          default its own: atlas's include :edn, its
;;                          registry files being its declarations
;;   :pack/runtime-diff     (fn [entry runtime]) → where code and the running
;;                          process disagree, or nil
;;
;; A pack's runtime half is a snapshot file the running process writes (the
;; Pathom pack's `snapshot!`): {:pack id :written epoch-ms :entities {dev-id
;; entry}}, at .meta-source/packs/<id>.edn or the pack's :snapshot option. The
;; index reads it beside the code: it fills what static reading couldn't
;; read, adds what only the process has, and checks where they disagree.
;;
;; `opts` is meta-source.edn's :packs map, with the project's root (a
;; canonical path) as :meta-source/root. What :pack/read returns is
;; cached per file, so it must be data. A pack needs :pack/find and
;; :pack/read, or :pack/data-files and :pack/read-data, or both.

(def ^:private packs-resource "meta-source/packs.edn")

(def pack-keys
  "Every key a pack may give, and how settled it is (docs/packs.md, The
   contract). A :stable key, which two packs or more give, changes only by
   addition: no key is removed or changes meaning. A :provisional one, which
   one pack gives, may still change, said in the release that changes it. A
   :pack/ key not here is refused, never ignored."
  {:pack/id :stable, :pack/kinds :stable, :pack/config-keys :stable, :pack/vocabulary :stable
   :pack/find :stable, :pack/read :stable, :pack/data-files :stable, :pack/read-data :stable
   :pack/data-keys? :stable, :pack/describes? :stable, :pack/merge :stable
   :pack/dataflow :stable, :pack/relations :stable, :pack/not-references :stable
   :pack/checks :stable, :pack/messages :stable, :pack/inexact :stable
   :pack/describe :stable, :pack/shape :stable
   :pack/kondo-config :stable, :pack/runtime-fill :stable, :pack/runtime-diff :stable
   ;; one pack each: atlas's
   :pack/id-key :provisional, :pack/dataflow-of :provisional, :pack/relations-of :provisional
   :pack/vocabulary-of :provisional, :pack/untyped :provisional, :pack/rules-of :provisional
   :pack/derive :provisional, :pack/runtime-kinds :provisional
   ;; one pack each: integrant's, the schema packs', Overarch's, grain's
   :pack/hands :provisional, :pack/depends :provisional, :pack/names :provisional
   :pack/schema-call? :provisional, :pack/members :provisional, :pack/inline-data-keys :provisional
   :pack/var-meta :provisional, :pack/depicts? :provisional, :pack/covers :provisional})

(defn available-packs
  "The packs on the classpath, in classpath order: each library of packs
   ships a meta-source/packs.edn resource, a vector of {:pack sym
   :config-keys #{k ...}}, the var holding a pack and the keys of
   meta-source.edn's :packs that enable it. Nothing is loaded here."
  []
  (into [] (comp (mapcat #(edn/read-string (slurp %))) (distinct))
        (enumeration-seq (.getResources (clojure.lang.RT/baseLoader) packs-resource))))

(defn- load-pack
  "The pack held by the var `sym`, which must be a map a pack can be."
  [sym]
  (let [p (some-> (requiring-resolve sym) deref)]
    (when-not (and (map? p) (or (and (:pack/find p) (:pack/read p))
                                (and (:pack/data-files p) (:pack/read-data p))))
      (throw (ex-info "A pack is a map with :pack/find and :pack/read, or :pack/data-files and :pack/read-data" {:pack sym})))
    (when-let [unknown (seq (sort (filter #(and (= "pack" (namespace %)) (not (contains? pack-keys %))) (keys p))))]
      (throw (ex-info (str sym " gives " (str/join ", " (map pr-str unknown))
                           ", which meta-source doesn't know (docs/packs.md lists the keys; a newer meta-source may have it)")
                      {:pack sym :unknown (vec unknown)})))
    p))

(defn enabled-packs
  "The packs `packs-config` (meta-source.edn's :packs) enables: each pack on
   the classpath (available-packs) one of whose config keys it has, and each
   qualified symbol in it, resolved to a project's own pack. A key no pack
   on the classpath is enabled by is an error, not a pack silently left out."
  [packs-config]
  (let [ks (set (keys packs-config))
        available (available-packs)
        unknown (sort (remove #(or (qualified-symbol? %) (some (fn [a] (contains? (:config-keys a) %)) available)) ks))
        _ (when (seq unknown)
            (throw (ex-info (str "No pack on the classpath is enabled by " (str/join ", " (map pr-str unknown))
                                 " in meta-source.edn's :packs: add the library that has it to the project's deps")
                            {:keys (vec unknown) :available (vec (sort (mapcat :config-keys available)))})))
        found (for [{:keys [pack config-keys]} available
                    :when (some ks config-keys)
                    :let [p (load-pack pack)]]
                (if (= (set config-keys) (set (:pack/config-keys p)))
                  p
                  (throw (ex-info (str pack "'s :pack/config-keys aren't the ones its " packs-resource " gives")
                                  {:pack pack :resource config-keys :pack/config-keys (:pack/config-keys p)}))))
        own (for [k ks :when (qualified-symbol? k)]
              (update (load-pack k) :pack/config-keys (fnil conj #{}) k))
        ps (vec (concat found (sort-by :pack/id own)))]
    (when-let [dup (seq (for [[k n] (frequencies (mapcat :pack/kinds ps)) :when (> n 1)] k))]
      (throw (ex-info "Two packs give sources of the same kind" {:kinds (vec dup)})))
    ps))

(defn- pack-opts
  "What a pack is given as `opts`: meta-source.edn's :packs map, with the
   project's root as :meta-source/root."
  [config]
  (assoc (:packs config) :meta-source/root (:root config)))

(defn- read-packs
  "{pack-id [result ...]} for `file`: each pack's :pack/read over its sites
   there, each once (a .cljc file reports each form per language): once per
   position, or, for a site with none (a pack that reads what the analysis
   gives, never the form), once per site."
  [file found packs-config own-ns aliases]
  (let [lines (delay (str/split-lines (slurp file)))
        src (delay (source-text @lines))
        opts {:read-cond :allow :features #{:clj}}
        res (resolver own-ns aliases)
        f {:own-ns own-ns :aliases aliases
           :form-at (fn [row col] (call-at @lines @src row col res opts))
           :read (fn [text] (read-with (java.io.PushbackReader. (java.io.StringReader. text)) res opts))
           ;; the first line from `row` on where `text` is written, as is
           :find-row (fn [text row] (some (fn [n] (when (str/includes? (nth @lines (dec n)) text) n))
                                          (range (max 1 row) (inc (count @lines)))))}]
    (into {} (for [[pack sites] found
                   :let [sites (sort-by :row (map first (vals (group-by #(if (:name-row %)
                                                                           [(:name-row %) (:name-col %)]
                                                                           (dissoc % :lang))
                                                                        sites))))]]
               [(:pack/id pack)
                ;; a pack that fails on a file costs that file, not the index
                (try (if-let [failed (some :pack-failed sites)]
                       [{:row 1 :kind (first (sort (:pack/kinds pack))) :skipped failed}]
                       (vec ((:pack/read pack) sites f packs-config)))
                     (catch Exception ex
                       [{:row (:row (first sites)) :kind (first (sort (:pack/kinds pack)))
                         :skipped (str "the pack failed reading this file: " (ex-message ex))}]))]))))

(defn- merge-policy
  "{key :union|:each}: meta-source.edn's :merge, plus what each enabled pack declares."
  [config packs]
  (apply merge (concat (keep :pack/merge packs) [(:merge config)])))

(defn- pack-rules
  "The rules each pack's :pack/rules-of derives from `entities` (static, {id
   entity}), as atlas's reads them from the project's invariants: {rule-id
   rule}, as a rules file holds. A rule whose id is an entity's is located
   at that entity's definition."
  [root packs entities]
  (vec (for [p packs
             :let [f (:pack/rules-of p)]
             :when f
             [id rule] (sort-by (comp pr-str key) (f (update-vals entities :entry)))
             :let [d (first (filter :line (get-in entities [id :definitions])))]]
         (cond-> {:id id :rule rule :pack (:pack/id p)}
           d (assoc :file (relative root (:file d)) :line (:line d))))))

(def reserved-verbs
  "The verbs meta-source itself acts on: :depends, a dependency (:deps, what
   :reaches follows); :consumes and :produces, the dataflow. Any other verb
   is a qualified keyword, a relation of the project's own that rules follow
   by name."
  #{:depends :consumes :produces})

(defn dependency?
  "True when an edge of `verb` is a dependency: declared :depends, or untyped
   (no source said what its key means). An edge of a verb of the project's
   own is one too when its relation says {:depends true}: `references` gives
   that as each edge's fourth element."
  [verb]
  (or (nil? verb) (= :depends verb)))

(defn- relation-claims
  "[[prop verb source]]: what each entry key's ids are, as meta-source.edn's
   :relations and :dataflow say, and each enabled pack's :pack/relations,
   :pack/relations-of, :pack/dataflow and :pack/dataflow-of (the -of fns
   derive it from `entities`, {id entry}: atlas's type-refs and ontologies)."
  [config packs entities]
  (let [of-relations (fn [m source]
                       (if (map? m)
                         ;; a prop's relation, or several, each naming where it
                         ;; comes from (:source): two that disagree conflict
                         (for [[prop r] m
                               c (if (sequential? r) r [r])
                               :let [from (when (map? c) (:source c))]]
                           [prop (when (map? c) (:verb c))
                            (if from (str (if (keyword? source) (name source) source) " " (pr-str from)) source)
                            c (when (map? c) (:depends c))])
                         [[nil nil source m]]))
        of-dataflow (fn [df source]
                      (for [[verb ps] (select-keys df [:consumes :produces]) p ps] [p verb source]))]
    (concat (of-relations (or (:relations config) {}) "meta-source.edn")
            (of-dataflow (:dataflow config) "meta-source.edn")
            (for [p packs
                  :let [source (or (:pack/id p) :pack)]
                  claim (concat (some-> (:pack/relations p) (of-relations source))
                                (when-let [f (:pack/relations-of p)] (of-relations (f entities) source))
                                (of-dataflow (:pack/dataflow p) source)
                                (when-let [f (:pack/dataflow-of p)] (of-dataflow (f entities) source)))]
              claim))))

(defn- relations
  "{:verbs {prop verb} :depending #{prop} :untyped {prop pack-id}
    :vocabulary #{ns} :problems [...]}: each entry key's verb, where its
   sources agree, and the keys of a verb of their own whose ids are
   dependencies too ({:verb v :depends true}: reach follows them,
   :related follows v). A key given two verbs, or :depends by one source and
   not another, is a :conflicting-relations error, naming who gave which, and
   stays untyped: never last-write-wins. A claim with no keyword key, no verb
   meta-source knows (reserved or qualified), a :depends that isn't true or
   false, or :depends true on dataflow, is a :relation-not-understood error.
   :untyped, {key pack-id}: the keys no source says anything of whose
   namespace is in the vocabulary of a pack with :pack/untyped :relation,
   each a relation by its own name; :vocabulary, every pack's namespaces."
  [config packs entities]
  (let [claims (relation-claims config packs entities)
        vocabulary-of (fn [p] (into (set (:pack/vocabulary p))
                                    (when-let [f (:pack/vocabulary-of p)] (f entities))))
        problem (fn [[prop verb _ _ depends]]
                  (cond (not (keyword? prop)) (if (nil? prop) ":relations is a map of entry key to {:verb v}" "an entry key is a keyword")
                        (not (or (contains? reserved-verbs verb) (qualified-keyword? verb)))
                        (str "a verb is one of " (pr-str (sort reserved-verbs)) " or a qualified keyword")
                        (not (contains? #{nil true false} depends)) ":depends is true or false"
                        (and (true? depends) (#{:consumes :produces} verb))
                        "dataflow is no dependency: :depends true goes with :depends or a verb of the project's own"))
        ;; what reach makes of a claim: :depends, or a verb of its own marked :depends true
        depends? (fn [[_ verb _ _ depends]] (or (= :depends verb) (true? depends)))
        by-prop (group-by first (remove problem claims))
        ;; a key no source says anything of, in a vocabulary whose pack has
        ;; :pack/untyped :relation: a relation by its own name
        said (set (keep first claims))
        untyped-ns (into {} (for [p packs :when (= :relation (:pack/untyped p))
                                  n (sort (vocabulary-of p))]
                              [n (:pack/id p)]))
        untyped (into (sorted-map-by #(compare (str %1) (str %2)))
                      (for [entry (vals entities) :when (map? entry)
                            k (keys entry)
                            :when (and (qualified-keyword? k) (not (said k)))
                            :let [pid (untyped-ns (namespace k))]
                            :when pid]
                        [k pid]))]
    {:verbs (into (into {} (for [[k _] untyped] [k k]))
                  (for [[prop cs] by-prop
                        :let [vs (distinct (map second cs))]
                        :when (and (= 1 (count vs)) (apply = (map depends? cs)))]
                    [prop (first vs)]))
     :untyped untyped
     :vocabulary (into #{} (mapcat vocabulary-of) packs)
     :depending (set (for [[prop cs] by-prop
                           :let [vs (distinct (map second cs))]
                           :when (and (= 1 (count vs)) (not= :depends (first vs)) (every? depends? cs))]
                       prop))
     :problems (vec (concat
                     (for [p packs
                           :let [u (:pack/untyped p)]
                           :when (and (some? u) (not= :relation u))]
                       {:severity :error :problem :relation-not-understood :source (or (:pack/id p) :pack)
                        :given u :reason ":pack/untyped is :relation (a key no source gives a verb is a dependency already)"})
                     (for [[prop verb source given :as c] claims
                           :let [reason (problem c)]
                           :when reason]
                       (cond-> {:severity :error :problem :relation-not-understood :source source :reason reason}
                         (keyword? prop) (assoc :property prop :given given)))
                     (for [[prop cs] (sort-by (comp str key) by-prop)
                           :let [vs (group-by second cs)
                                 ds (group-by depends? cs)]
                           :when (or (< 1 (count vs)) (< 1 (count ds)))]
                       (cond-> {:severity :error :problem :conflicting-relations :property prop
                                :verbs (into (sorted-map-by #(compare (str %1) (str %2)))
                                             (for [[v vcs] vs] [v (vec (distinct (map #(nth % 2) vcs)))]))}
                         ;; one verb, given as a dependency by some and not others
                         (and (= 1 (count vs)) (< 1 (count ds)))
                         (assoc :depends (into (sorted-map) (for [[d dcs] ds] [d (vec (distinct (map #(nth % 2) dcs)))])))))))}))

(defn- dataflow-of
  "{:consumes [k ...] :produces [k ...]}: the entry keys whose verb is
   :consumes or :produces."
  [verbs]
  {:consumes (vec (sort (for [[p v] verbs :when (= :consumes v)] p)))
   :produces (vec (sort (for [[p v] verbs :when (= :produces v)] p)))})

(defn- snapshot-file
  "Where `pack`'s runtime snapshot is: its :snapshot option, or
   .meta-source/packs/<id>.edn, under `root`."
  [root packs-config pack]
  (under root (or (some #(get-in packs-config [% :snapshot]) (:pack/config-keys pack))
                  (str ".meta-source/packs/" (name (:pack/id pack)) ".edn"))))

(defn- pack-data-files
  "[[pack [canonical-path ...]] ...] for the packs that read data files."
  [root packs-config packs]
  (vec (for [p packs :when (:pack/data-files p)]
         [p (vec (distinct (for [d ((:pack/data-files p) packs-config)
                                 :let [f (under root d)]
                                 path (cond (.isDirectory f) (files-under root [d] [".edn"])
                                            (.isFile f) [(canonical f)])]
                             path)))])))

(defn- read-snapshots
  "[{:pack-id :kind :file :written :entities}] for each enabled pack whose
   snapshot file exists and reads."
  [root packs-config packs]
  (vec (for [p packs
             :let [f (snapshot-file root packs-config p)]
             :when (.isFile f)
             :let [data (try (edn/read-string (slurp f)) (catch Exception _ nil))]
             :when (map? (:entities data))]
         {:pack-id (:pack/id p) :kind (first (sort (:pack/kinds p))) :file (canonical f)
          :written (:written data) :entities (:entities data)})))

(defn- instant [ms] (when ms (str (java.time.Instant/ofEpochMilli ms))))

(defn- pack-kinds [idx] (set (mapcat :pack/kinds (:packs idx))))

(defn- pack-of [idx kind] (first (filter #(contains? (:pack/kinds %) kind) (:packs idx))))

(defn describe
  "The line a pack gives an editor for `entry`, or nil. A picture of the
   system (:pack/depicts?) gives its own, `depict`."
  [idx entry]
  (some #(when-let [d (:pack/describe %)] (d entry)) (remove :pack/depicts? (:packs idx))))

(defn depict
  "The line a picture of the system (an architecture model) gives for
   `entry`, or nil."
  [idx entry]
  (some #(when-let [d (:pack/describe %)] (d entry)) (filter :pack/depicts? (:packs idx))))

;; =============================================================================
;; Code (clj-kondo)
;; =============================================================================

(def ^:private kondo
  (delay
    (if bb?
      (do ((requiring-resolve 'babashka.pods/load-pod) 'clj-kondo/clj-kondo "2026.01.19")
          (requiring-resolve 'pod.borkdude.clj-kondo/run!))
      (or (try (requiring-resolve 'clj-kondo.core/run!) (catch Exception _ nil))
          (throw (ex-info "meta-source.index needs clj-kondo on the classpath" {}))))))

(defn- kondo-config-dir
  "The project's .clj-kondo directory under `root`, or nil."
  [root]
  (let [d (io/file root ".clj-kondo")]
    (when (.isDirectory d) (canonical d))))

(defn- kondo-config-stamps
  "{path mtime} for the project's clj-kondo config: its config.edn, the
   configs it imports and its hooks, not its .cache. When one changes, the
   code is analysed again."
  [root]
  (when-let [d (kondo-config-dir root)]
    (into (sorted-map)
          (for [^java.io.File f (file-seq (io/file d))
                :let [rel (relative d (canonical f))]
                :when (and (.isFile f) (not (str/starts-with? rel ".cache")))]
            [rel (.lastModified f)]))))

(defn- pack-code-stamps
  "What the enabled packs' code is, so that a pack changed since the cache
   was written isn't answered from it: for each source root a pack's
   namespace loads from, {path mtime} of its .clj, .cljc and .edn files when
   it is a directory (a project's own pack, a checkout), else the URL it
   loads from (a jar, whose URL names its version). A git dep is a directory
   pinned by commit, so its stamps never change."
  [packs-config]
  (let [ks (set (keys packs-config))
        syms (distinct (concat (filter qualified-symbol? ks)
                               (for [{:keys [pack config-keys]} (available-packs)
                                     :when (some ks config-keys)]
                                 pack)))
        roots (distinct
               (for [sym syms
                     :let [base (-> (namespace sym) (str/replace "-" "_") (str/replace "." "/"))
                           [rel url] (some #(when-let [u (io/resource (str base %))] [(str base %) u])
                                           [".clj" ".cljc"])]
                     :when url]
                 (if (= "file" (.getProtocol ^java.net.URL url))
                   (let [path (.getPath (io/file (.toURI ^java.net.URL url)))]
                     (io/file (subs path 0 (- (count path) (count rel)))))
                   (str url))))]
    (into (sorted-map)
          (for [r roots]
            (if (string? r)
              [r r]
              [(canonical r)
               (into (sorted-map)
                     (for [^java.io.File f (file-seq r)
                           :when (and (.isFile f) (re-find #"\.(clj|cljc|edn)$" (.getName f)))]
                       [(relative (canonical r) (canonical f)) (.lastModified f)]))])))))

(defn- analyse-code
  "{file {:vars [..] :calls [..] :keywords [..] :pack-results {pack-id [..]}}}
   for `files`, the parts of clj-kondo's analysis the index uses, and what
   each enabled pack reads there. A var carrying `id-key`, or an enabled
   pack's :pack/id-key, in its meta gets that :dev-id; with a pack's, it is
   :linked-by-pack that pack. clj-kondo reads the project's own .clj-kondo config under
   `root` (its :lint-as and hooks, the configs it imports), as the editor's
   clj-kondo does, wherever meta-source runs from: macros the project
   teaches clj-kondo are analysed as what they define."
  [root files packs packs-config id-key calls-by-id]
  (if (empty? files)
    {}
    (let [{:keys [analysis]} (@kondo (cond-> {:lint (vec files)
                                              :config (merge-with merge
                                                                  (apply merge-with merge (keep :pack/kondo-config packs))
                                                                  {:output {:canonical-paths true}
                                                                   :linters ^:replace {}
                                                                   :analysis {:var-definitions {:meta (vec (distinct (concat [id-key] (keep :pack/id-key packs) (mapcat :pack/var-meta packs))))}
                                                                              :keywords true}})}
                                       (kondo-config-dir root) (assoc :config-dir (kondo-config-dir root))))
          by-file (fn [k xf] (group-by :filename (into [] xf (get analysis k))))
          ;; the project's meta key, and each pack's own (atlas's :atlas.source/id)
          pack-keys (into {} (for [p packs :let [k (:pack/id-key p)] :when k] [k (:pack/id p)]))
          vars (by-file :var-definitions
                        (map (fn [{:keys [meta] :as d}]
                               (let [k (first (filter #(get meta %) (cons id-key (keys pack-keys))))]
                                 (cond-> (select-keys d [:filename :ns :name :row :end-row :private :defined-by])
                                   k (assoc :dev-id (get meta k))
                                   (pack-keys k) (assoc :linked-by-pack (pack-keys k)))))))
          ;; calls and keywords outside any var too: an implementation a pack
          ;; locates by its rows (an inline fn in a top-level register!) owns them
          calls (by-file :var-usages
                         (comp (filter :from)
                               (map #(select-keys % [:filename :from :from-var :to :name :row :col :end-row :end-col]))))
          own-ns (into {} (for [{:keys [filename name]} (:namespace-definitions analysis)] [filename (str name)]))
          aliases (update-vals (group-by :filename (filter :alias (:namespace-usages analysis)))
                               #(into {} (for [{:keys [alias to]} %] [(str alias) (str to)])))
          ;; a :refer in an ns form names a var; it is never a form to read
          for-packs (update analysis :var-usages #(remove :refer %))
          ;; a pack that fails finding its forms costs that pack, not the index:
          ;; the failure is reported at the first file, as a form not read
          ;; (comment ...) blocks are REPL scratch, not declarations: a pack's
          ;; site inside one isn't read. {file [[start end] ...]}, positions [row col]
          ;; Only a block written in the source: a (comment ...) a clj-kondo hook
          ;; makes (Penpot's sv/defmethod hook wraps the docstring in one) has
          ;; :derived-location, the position of the whole call it rewrites.
          comments (update-vals (group-by :filename (for [u (:var-usages analysis)
                                                          :when (and (= 'clojure.core (:to u)) (= 'comment (:name u)) (:end-row u)
                                                                     (not (:derived-location u)))]
                                                      u))
                                #(vec (for [u %] [[(:row u) (:col u)] [(:end-row u) (:end-col u)]])))
          in-comment? (fn [{:keys [filename row name-row name-col]}]
                        (let [at [(or name-row row) (or name-col 0)]]
                          (some (fn [[start end]] (and (pos? (compare at start)) (neg? (compare at end))))
                                (get comments filename))))
          found (vec (for [p packs :when (:pack/find p)]
                       [p (try (group-by :filename (vec (remove in-comment? ((:pack/find p) for-packs packs-config))))
                               (catch Exception ex
                                 {(canonical (first files))
                                  [{:filename (canonical (first files)) :row 1 :name-row 1 :name-col 1
                                    :pack-failed (str "the pack failed finding its forms: " (or (ex-message ex) (str (type ex))))}]}))]))
          kws (by-file :keywords
                       (comp (filter #(and (:from %) (:ns %)))
                             (map #(select-keys % [:filename :from :from-var :ns :name :row :col]))))
          ;; a call to a fn :calls-by-id names, whose first argument is a literal
          ;; keyword: (exec-fn :fn/load ...) calls the entity :fn/load
          id-calls (into {} (for [[f us] calls]
                              [f (vec (for [u us
                                            :when (contains? calls-by-id (symbol (str (:to u)) (str (:name u))))
                                            :let [k (first (sort-by (juxt :row :col)
                                                                    (for [k (get kws f)
                                                                          :when (or (> (:row k) (:row u))
                                                                                    (and (= (:row k) (:row u)) (> (:col k) (:col u))))
                                                                          :when (<= (:row k) (or (:end-row u) (:row u)) )]
                                                                      k)))]
                                            :when k]
                                        {:filename f :from (:from u) :from-var (:from-var u) :row (:row u)
                                         :id (keyword (str (:ns k)) (str (:name k)))}))]))]
      (into {} (for [f files :let [f (canonical f)]]
                 [f {:vars (vec (get vars f)) :calls (vec (get calls f)) :keywords (vec (get kws f))
                     :id-calls (get id-calls f [])
                     :pack-results (let [here (for [[p by-file] found :let [sites (get by-file f)] :when (seq sites)] [p sites])]
                                     (if (seq here)
                                       (read-packs f here packs-config (get own-ns f "user") (get aliases f {}))
                                       {}))}])))))

;; =============================================================================
;; Building
;; =============================================================================

(defn- mtime [path] (.lastModified (io/file path)))

(def ^:private transit
  "cognitect.transit's reader and writer fns when it is on the classpath (it
   is built into bb). The cache is ~10x faster to read as transit than EDN."
  (delay (try {:writer (requiring-resolve 'cognitect.transit/writer) :write (requiring-resolve 'cognitect.transit/write)
               :reader (requiring-resolve 'cognitect.transit/reader) :read (requiring-resolve 'cognitect.transit/read)}
              (catch Exception _ nil))))

(defn- write-cache [path c]
  (io/make-parents path)
  (if-let [{:keys [writer write]} @transit]
    (with-open [o (io/output-stream path)] (write (writer o :json) c))
    (spit path (pr-str c))))

(defn- read-cache [path config]
  (try
    (let [c (if-let [{:keys [reader read]} @transit]
              (with-open [i (io/input-stream path)] (read (reader i :json)))
              (edn/read-string (slurp path)))]
      (when (and (= cache-version (:version c)) (= config (:config c))) c))
    (catch Exception _ nil)))

(declare build*)

(defn build
  "The index of the project at `root`. `:registry` and `:src` are directories
   under root holding the EDN registry files and the source. With `:cache`, a
   file path, the code analysis is reused for unchanged source files and the
   cache rewritten. With `:previous`, an index this fn returned, that index
   is the cache instead: a long-lived process refreshes in memory, and the
   registry files are re-read only when one of them changed."
  [{:keys [root registry src cache previous packs dataflow id-key] :as opts
    :or {root "." id-key default-id-key}}]
  (let [config {:root (canonical root) :registry (vec registry) :src (vec src)
                :packs (or packs {}) :dataflow dataflow :relations (:relations opts)
                :merge (:merge opts) :id-key id-key
                :rules (vec (:rules opts))
                ;; the source directories of libraries (:libs): read, never reported on
                :lib-src (vec (:lib-src opts))
                ;; fns whose first argument, a literal keyword, is the entity they call
                :calls-by-id (vec (sort (map symbol (:calls-by-id opts))))
                ;; what the project states it knows isn't read here (another
                ;; tool reads it): not reported as :not-covered
                :not-covered (let [{:keys [languages libraries]} (:not-covered opts)]
                               {:languages (vec (sort languages)) :libraries (vec (sort libraries))})
                ;; a changed clj-kondo config changes what the code analyses to
                :kondo-config (kondo-config-stamps root)
                ;; and a changed pack, what it reads there
                :pack-code (pack-code-stamps (or packs {}))}
        edn-files (vec (files-under root registry [".edn"]))
        src-files (files-under root src [".clj" ".cljc" ".cljs"])
        cached (cond
                 (and previous (= config (:config previous))) previous
                 cache (read-cache cache config))
        packs (enabled-packs (:packs config))
        stamps (into {} (map (juxt identity mtime)) src-files)
        data-files (pack-data-files root (pack-opts config) packs)
        rule-files (vec (distinct (for [d (:rules opts)
                                        :let [f (under root d)]
                                        path (cond (.isDirectory f) (files-under root [d] [".edn"])
                                                   (.isFile f) [(canonical f)])]
                                    path)))
        edn-stamps (into {} (map (juxt identity mtime))
                         (concat edn-files
                                 rule-files
                                 (for [p packs :let [f (snapshot-file root (:packs config) p)] :when (.isFile f)] (canonical f))
                                 (mapcat second data-files)))]
    (if (and previous (identical? cached previous) (= stamps (:stamps previous)) (= edn-stamps (:edn-stamps previous)))
      (assoc previous :analysed 0)
      (build* config packs data-files root cache cached stamps edn-stamps edn-files src-files rule-files))))

(defn- read-rules
  "[{:id :rule :file :line}] and read problems, from the rules files."
  [root files]
  (let [read (for [f files]
               (try {:rules (for [[id rule line] (or (read/keyed-lines (slurp f))
                                                     (throw (ex-info "a rules file holds a map of rule id to rule" {})))]
                              {:id id :rule rule :file (relative root f) :line line})}
                    (catch Exception ex
                      {:problem {:problem :unreadable-rules-file :file (relative root f) :message (ex-message ex)}})))]
    {:rules (vec (mapcat :rules read)) :problems (vec (keep :problem read))}))

(defn- build* [config packs data-files root cache cached stamps edn-stamps edn-files src-files rule-files]
  (let [fresh? #(and (= (stamps %) (get-in cached [:stamps %])) (contains? (:code cached) %))
        stale (remove fresh? src-files)
        code (merge (select-keys (:code cached) (filter fresh? src-files))
                    (analyse-code root stale packs (pack-opts config) (:id-key config) (set (:calls-by-id config))))
        ;; registry files: re-read only the ones that changed
        edn (into {} (for [f edn-files]
                       [f (if (= (edn-stamps f) (get-in cached [:edn-stamps f]))
                            (get-in cached [:edn f])
                            (try {:located (read-registry-file f)}
                                 (catch Exception ex
                                   {:problem {:problem :unreadable-registry-file :file (relative root f) :message (ex-message ex)}})))]))
        ;; packs reading data files: all of a pack's files at once
        data-results (vec (for [[p files] data-files
                                :let [fs (vec (for [f files] {:file f :path (relative root f) :text (slurp f)}))]
                                r (try ((:pack/read-data p) fs (pack-opts config))
                                       (catch Exception ex
                                         [{:file (first files) :row 1 :kind (first (sort (:pack/kinds p)))
                                           :skipped (str "the pack failed reading its files: " (ex-message ex))}]))]
                            r))
        ;; sources: each registry file
        sources (concat
                 (for [[f {:keys [located]}] edn :when located]
                   {:label f :file f :kind :edn
                    :lines (update-vals located :line) :entities (update-vals located :entry)})
                 ;; packs: one source per entry a pack reads, from code or data files
                 ;; :dropped, the props a pack read as code rather than data
                 (for [{:keys [file row kind dev-id entry dropped refers var impl-range body-range]}
                       (concat (for [[f {:keys [pack-results]}] code
                                     [_ results] (sort-by key pack-results)
                                     r results]
                                 (assoc r :file f))
                               data-results)
                       :when dev-id]
                   {:label (str file ":" row ":" dev-id) :file file :kind kind :dropped dropped :refers refers :var var
                    :impl-range impl-range :body-range body-range :lines {dev-id row} :entities {dev-id entry}})
                 ;; a call by id: the entity is called there, as a var call would
                 (for [[f {:keys [id-calls]}] code
                       {:keys [row id]} id-calls]
                   {:label (str f ":" row ":" id ":call") :file f :kind :call-by-id :refers true
                    :lines {id row} :entities {id {:meta-source/called-by-id true}}}))
        by-label (into {} (map (juxt :label identity)) sources)
        data-key-kinds (set (mapcat :pack/kinds (filter :pack/data-keys? packs)))
        describing-kinds (set (mapcat :pack/kinds (filter :pack/describes? packs)))
        depicting-kinds (set (mapcat :pack/kinds (filter :pack/depicts? packs)))
        merged (merge/merge-sources (for [{:keys [label entities]} sources] {:source label :entities entities})
                                    (merge-policy config packs))
        definition (fn [id label]
                     (let [{:keys [file kind lines dropped refers entities]} (by-label label)]
                       (cond-> {:file file :line (get lines id) :kind kind
                                :keys (vec (sort (for [[k ls] (get-in merged [:provenance id]) :when (contains? ls label)] k)))}
                         (seq dropped) (assoc :dropped dropped)
                         refers (assoc :refers true)
                         ;; what a schema said, so each shape shows even when they conflict
                         (data-key-kinds kind) (assoc :given (get entities id)))))
        static (into {} (for [[id entry] (:entities merged)
                              :let [defs (mapv #(definition id %) (merge/sources-of (:provenance merged) id))
                                    ;; what a pack declares (a component, a resolver, a
                                    ;; data key's schema) before what a describing pack
                                    ;; or EDN adds to it, then a picture of it (a
                                    ;; model), and all before a place that only
                                    ;; refers to it
                                    primary (or (first (filter #(data-key-kinds (:kind %)) defs))
                                                (first (remove #(or (= :edn (:kind %)) (:refers %) (describing-kinds (:kind %))) defs))
                                                (first (remove #(or (= :edn (:kind %)) (:refers %) (depicting-kinds (:kind %))) defs))
                                                (first (remove #(or (:refers %) (depicting-kinds (:kind %))) defs))
                                                (first (remove #(or (= :edn (:kind %)) (:refers %)) defs))
                                                (first (remove :refers defs))
                                                (first defs))]]
                          [id (cond-> (assoc primary :entry entry :definitions defs)
                                ;; a unioned key: where each of its values was given
                                (get-in merged [:value-provenance id])
                                (assoc :given-by (update-vals (get-in merged [:value-provenance id])
                                                              (fn [by-v] (update-vals by-v (fn [ls] (mapv #(definition id %) ls)))))))]))
        ;; what packs derive from what was read (atlas's types for routes and
        ;; components): facts that fill a key no source gave, never one one did
        static (reduce (fn [st p]
                         (if-let [f (:pack/derive p)]
                           (let [seen (into {} (for [[id e] st] [id {:entry (:entry e) :kinds (set (map :kind (:definitions e)))}]))]
                             (reduce (fn [st [id facts]]
                                       (let [e (get st id)
                                             new (into {} (remove #(contains? (:entry e) (key %))) facts)]
                                         (if (and e (seq new))
                                           (-> st
                                               (update-in [id :entry] merge new)
                                               (update-in [id :definitions] conj {:kind (first (sort (:pack/kinds p))) :derived (:pack/id p)
                                                                                  :keys (vec (sort (keys new)))}))
                                           st)))
                                     st (try (f seen (pack-opts config)) (catch Exception _ nil))))
                           st))
                       static packs)
        rules-read (read-rules root rule-files)
        ;; packs' runtime snapshots: fill what static reading couldn't read,
        ;; add what only the running process has
        snapshots (read-snapshots root (:packs config) packs)
        pack-of-id (into {} (for [p packs] [(:pack/id p) p]))
        static (reduce (fn [st {:keys [pack-id kind file written entities]}]
                         (let [fill (or (:pack/runtime-fill (pack-of-id pack-id)) (fn [e _] e))]
                           (reduce (fn [st [id rentry]]
                                     (let [d {:kind kind :runtime true :written written :snapshot file
                                              :keys (vec (sort (keys rentry)))}]
                                       (if-let [e (get st id)]
                                         (assoc st id (-> e
                                                          (update :entry fill rentry)
                                                          (update :definitions conj d)
                                                          (assoc :runtime {:pack-id pack-id :entry rentry :written written})))
                                         (assoc st id (assoc d :entry rentry :definitions [d]
                                                             :runtime {:pack-id pack-id :entry rentry :written written})))))
                                   st entities)))
                       static snapshots)
        ;; a var carrying the meta key for an id no source defines: an entity
        ;; with its binding only, which hover, uses and checks still see
        bindings (into {} (for [[f {:keys [vars]}] code
                                {:keys [dev-id row] :as v} vars
                                :when (and dev-id (not (contains? static dev-id)))
                                :let [d {:file f :line row :kind :binding :keys []}]]
                            [dev-id (assoc d :entry {} :definitions [d])]))
        rels (relations config packs (update-vals static :entry))]
    (when (and cache (or (seq stale) (not= (:stamps cached) stamps)))
      (write-cache cache {:version cache-version :config config :stamps stamps :code code}))
    {:root (canonical root)
     :config config
     :rules (into (:rules rules-read) (pack-rules root packs static))
     :rules-problems (:problems rules-read)
     :packs packs
     :relations (:verbs rels)
     :depending (:depending rels)
     ;; {key pack-id}: the keys a relation by their own name because no source
     ;; gives them a verb and they are in that pack's :pack/untyped :relation
     ;; vocabulary
     :untyped-relations (:untyped rels)
     ;; every pack's key namespaces, :pack/vocabulary-of's among them
     :vocabulary (:vocabulary rels)
     :relations-problems (:problems rels)
     :dataflow (dataflow-of (:verbs rels))
     :stamps stamps
     :edn-stamps edn-stamps
     :edn edn
     :entities (merge bindings static)
     ;; vars a pack says implement an id: {ns/name dev-id}
     :pack-links (into {} (for [{:keys [var entities]} sources :when var] [var (key (first entities))]))
     ;; code a pack says implements an id, by its rows, with no var of its own:
     ;; {dev-id {:filename :row :end-row}}
     :impl-ranges (into {} (for [{:keys [file impl-range entities]} sources :when impl-range]
                             [(key (first entities)) (assoc impl-range :filename file)]))
     ;; code a pack says is an id's own, by its rows, for its calls only: an
     ;; integrant init-key method. Unlike an implementation, it keeps no
     ;; contract. {dev-id {:filename :row :end-row}}
     :body-ranges (into {} (for [{:keys [file body-range entities]} sources :when body-range]
                             [(key (first entities)) (assoc body-range :filename file)]))
     :code code
     :analysed (count stale)
     :pack-snapshots (mapv #(-> % (dissoc :entities) (assoc :ids (set (keys (:entities %))))) snapshots)
     :pack-data-results data-results
     ;; source files in languages the index doesn't read: {language [path ...]}
     :other-sources (other-sources root)
     :read-problems (concat (keep :problem (vals edn))
                            (for [c (:conflicts merged)]
                              (update c :values (fn [vs] (mapv (fn [v] (update v :sources #(mapv (fn [l] (let [{:keys [file lines]} (by-label l)]
                                                                                                          {:file (relative root file) :line (get lines (:dev-id c))})) %))) vs)))))}))

;; =============================================================================
;; Views
;; =============================================================================

(defn- all-vars [idx] (mapcat :vars (vals (:code idx))))

(defn linked-vars
  "{dev-id [var-definition ...]} for the vars that name a dev-id: by the
   meta key, or because a pack says the var implements it (an s/fdef names
   its var). A var may implement both."
  [idx]
  (let [links (:pack-links idx)]
    (group-by :dev-id (concat (filter :dev-id (all-vars idx))
                              ;; one var per name: a (declare f) before the defn is not a second var
                              (for [[sym vs] (group-by #(symbol (str (:ns %)) (str (:name %))) (all-vars idx))
                                    :let [id (get links sym)
                                          v (or (last (remove #(= 'clojure.core/declare (:defined-by %)) vs)) (last vs))]
                                    :when (and id (not= id (:dev-id v)))]
                                (assoc v :dev-id id :linked-by :pack))))))

(defn- impl-ranges-in
  "{filename [[dev-id {:row :end-row}] ...]}: the implementations a pack
   locates by rows."
  [idx]
  (group-by (comp :filename second) (:impl-ranges idx)))

(defn- range-owner
  "The id whose implementation, located by rows, holds `row` of `filename`."
  [by-file filename row]
  (when row
    (some (fn [[id r]] (when (and (:row r) (:end-row r) (<= (:row r) row (:end-row r))) id)) (get by-file filename))))

(declare references)

(defn- depends-on
  "{id #{id}}: what each entity depends on by its entry: the ids it names
   under a key whose verb is :depends or that has none (a key with another
   verb is a relation of its own, not a dependency), and what its pack
   resolves its names to (an integrant ref to a key that others derive
   from: :pack/depends). With `declared?`, only what some source said is a
   dependency: a key no source types (untyped) is left out."
  ([idx] (depends-on idx false))
  ([idx declared?]
   (let [resolved (apply merge-with into (keep #(when-let [f (:pack/depends %)] (f (:entities idx))) (:packs idx)))]
     (into {} (for [[id e] (:entities idx)
                    :let [ds (into (set (for [[_ x verb dep?] (references idx (:entry e))
                                              :when (and dep? (or verb (not declared?)))]
                                          x))
                                   (get resolved id))]
                    :when (seq ds)]
                [id (disj ds id)])))))

(defn- untyped-edges
  "{id {id #{key}}}: for each entity, what it names under keys no source
   types (dependencies until something says otherwise), by those keys."
  [idx]
  (into {} (for [[id e] (:entities idx)
                 :let [m (reduce (fn [m [k x verb]] (if verb m (update m x (fnil conj #{}) k)))
                                 {} (references idx (:entry e)))
                       m (dissoc m id)]
                 :when (seq m)]
             [id m])))


(def ^:private inexact-fallback
  {:inexact/hands-unknown "what its builder hands it isn't known: what it reaches isn't in the graph"
   :inexact/config-outside-builds "its builder uses its config outside the calls that build it: what it reaches isn't in the graph"
   :inexact/inline-uses-config "it is written in a component that uses its config, which it may close over: what it reaches isn't in the graph"
   :inexact/holder-wraps "a component that takes it holds others, which may wrap it: what it reaches isn't in the graph"})

(defn- inexact-pattern
  "How the packs name `reason`, an edge that isn't exact, for the entities
   `ids` involved: {:pattern :lost}, from the :pack/inexact of the first of
   their packs that names it, else of any pack. No pack naming it, the reason
   itself and a line saying what is lost."
  [idx reason ids]
  (let [own (for [id ids d (get-in idx [:entities id :definitions])
                  :let [p (pack-of idx (:kind d))] :when p] p)]
    (or (some #(get-in % [:pack/inexact reason]) (concat own (:packs idx)))
        {:pattern reason :lost (inexact-fallback reason)})))
(defn edges
  "What the entities' code says they depend on, beyond what their entries
   name: {:calls :provided-by :given :inexact}.

   - :calls {id #{id}}: an entity's code (its linked var, or the rows a pack
     located: an inline implementation, an init-key method) calls the var
     another entity is linked to.
   - :provided-by {id #{id}}: an entity defined inside a var (a route in the
     fn that builds a route tree) and the entity whose code calls that var
     (the component whose init-key builds the routes).
   - :given {id #{id}}: what such an entity is handed, exactly, when its
     builder follows the pattern (docs/pattern.md): the components behind the
     config keys its init-key destructures and passes to the call building it.
   - :inexact {id #{{:pattern :at ...}}}: an entity whose reach isn't exact,
     and the pattern rule broken that makes it so, as the packs involved name
     it (inexact-pattern). Nothing is guessed for it. The reasons:
     :inexact/hands-unknown, what a builder hands isn't known, or the value
     handed is the whole config or one rebound in the body;
     :inexact/config-outside-builds, a builder uses its config outside the
     calls that build, which may wrap all it builds;
     :inexact/inline-uses-config, an entity written in a component's own rows
     that uses its config, which the entity may close over;
     :inexact/holder-wraps, a component taking what was built (depending on
     its builder, transitively) holds other components, which may wrap it."
  [idx]
  (let [var->id (into {} (for [[id vs] (linked-vars idx) v vs] [[(symbol (str (:ns v))) (symbol (str (:name v)))] id]))
        ranges (group-by (comp :filename second) (concat (:impl-ranges idx) (:body-ranges idx)))
        owner (fn [c] (or (when (:from-var c) (var->id [(symbol (str (:from c))) (symbol (str (:from-var c)))]))
                          (when-not (:from-var c) (range-owner ranges (:filename c) (:row c)))))
        ;; {[ns name] #{id}}: the entities whose definition is written inside a var
        defined-in (let [defs (for [[id e] (:entities idx) d (:definitions e)
                                    :when (and (:file d) (:line d) (not (:refers d)))]
                                [id d])
                         by-file (group-by (comp :file second) defs)]
                     (into {} (for [v (all-vars idx)
                                    :let [k [(symbol (str (:ns v))) (symbol (str (:name v)))]
                                          own (var->id k)
                                          ids (set (for [[id d] (get by-file (:filename v))
                                                         :when (and (not= id own) (:row v) (:end-row v)
                                                                    (<= (:row v) (:line d) (:end-row v)))]
                                                     id))]
                                    :when (seq ids)]
                                [k ids])))
        builders (set (for [[ns n] (keys defined-in)] (str ns "/" n)))
        ;; {component #{id}}: entities written inside a component's own rows
        ;; (a route tree in an init-key's body), no call between them
        defined-inline (let [defs (for [[id e] (:entities idx) d (:definitions e)
                                        :when (and (:file d) (:line d) (not (:refers d)))]
                                    [id d])
                             by-file (group-by (comp :file second) defs)]
                         (into {} (for [[c r] (:body-ranges idx)
                                        :let [ids (set (for [[id d] (get by-file (:filename r))
                                                             :when (and (not= id c) (<= (:row r) (:line d) (:end-row r)))]
                                                         id))]
                                        :when (seq ids)]
                                    [c ids])))
        add (fn [m k v] (if (and k v (not= k v)) (update m k (fnil conj #{}) v) m))
        ;; where an entity's code uses what it was given, as its pack reads it
        hands (memoize (fn [id] (let [entry (get-in idx [:entities id :entry])]
                                  (some #(when-let [f (:pack/hands %)] (f entry)) (:packs idx)))))
        {:keys [calls provided-by builds]}
        (reduce (fn [acc c]
                  (if-let [from (owner c)]
                    (let [k [(:to c) (:name c)]
                          built (defined-in k)]
                      (as-> acc a
                        (update a :calls add from (var->id k))
                        (reduce #(update %1 :provided-by add %2 from) a built)
                        (reduce #(update %1 :builds conj [%2 from (str (:to c) "/" (:name c))]) a built)))
                    acc))
                {:calls {} :provided-by (reduce (fn [m [c ids]] (reduce #(update %1 %2 (fnil conj #{}) c) m ids)) {} defined-inline)
                 :builds #{}}
                (for [c (mapcat :calls (vals (:code idx)))]
                  (update c :to #(symbol (str %)))))
        ;; exactly what each built entity is handed, or why it isn't known
        handed (reduce (fn [acc [r from v]]
                         (let [h (hands from)
                               ;; the uses inside the call building it: a body-bound value
                               ;; or the whole config there isn't followed (I5)
                               mine (when (sequential? h) (filter (fn [[_ callees]] (some #{v} callees)) h))
                               ;; the config's own uses outside every call that builds (a
                               ;; body-bound value carries the config only through such a
                               ;; use, its binding)
                               loose (when (sequential? h) (remove (fn [[k callees]] (or (= :rebound k) (some builders callees))) h))]
                           (cond
                             (or (not (sequential? h)) (some #(#{:unknown :rebound} (first %)) mine))
                             (update-in acc [:inexact r] (fnil conj #{}) {:reason :inexact/hands-unknown :at from})
                             (seq loose)
                             (update-in acc [:inexact r] (fnil conj #{}) {:reason :inexact/config-outside-builds :at from})
                             :else (reduce #(update %1 :given add r %2) acc (mapcat first mine)))))
                       {:given {} :inexact {}}
                       builds)
        ;; written inline in an init-key: exact only when it uses no config,
        ;; which an inline handler could close over (R4: routes in route fns)
        handed (reduce (fn [acc [c r]]
                         (let [h (hands c)]
                           (cond
                             (and (sequential? h) (empty? h)) acc
                             (not (sequential? h)) (update-in acc [:inexact r] (fnil conj #{}) {:reason :inexact/hands-unknown :at c})
                             :else (update-in acc [:inexact r] (fnil conj #{}) {:reason :inexact/inline-uses-config :at c}))))
                       handed
                       (for [[c ids] defined-inline r ids] [c r]))
        ;; what takes the routes and holds anything else may wrap them
        deps (depends-on idx)
        users (reduce (fn [m [from tos]] (reduce #(update %1 %2 (fnil conj #{}) from) m tos)) {} deps)
        takers (memoize (fn [c] (loop [todo [c] seen #{}]
                                  (if-let [x (peek todo)]
                                    (let [n (remove seen (users x))]
                                      (recur (into (pop todo) n) (into seen n)))
                                    seen))))
        builder-ids (set (mapcat val provided-by))
        handed (reduce (fn [acc [r from]]
                         (let [ks (takers from)
                               route-chain (conj ks from)]
                           (reduce (fn [acc k]
                                     (let [held (sort (remove #(or (route-chain %) (builder-ids %)) (deps k)))]
                                       (if (seq held)
                                         (update-in acc [:inexact r] (fnil conj #{}) {:reason :inexact/holder-wraps :at k :holds (vec held)})
                                         acc)))
                                   acc ks)))
                       handed
                       (for [[r froms] provided-by from froms] [r from]))
        ;; each reason as the packs of the entities involved name it
        named (into {} (for [[r xs] (:inexact handed)]
                         [r (set (for [{:keys [reason at] :as x} xs]
                                   (-> x (dissoc :reason)
                                       (assoc :pattern (:pattern (inexact-pattern idx reason [r at]))))))]))]
    (merge {:calls calls :provided-by provided-by} (assoc handed :inexact named))))

(defn- impl-of
  "Where `id` is implemented: its var, or the rows a pack located."
  [idx id]
  (or (first (get (linked-vars idx) id))
      (some-> (get-in idx [:impl-ranges id]) (assoc :inline true))))

(defn- loc [idx {:keys [file line filename row end-row ns name kind] :as m}]
  (cond
    (and (:runtime m) (not file)) {:pack kind :runtime-as-of (instant (:written m))
                                   :snapshot (relative (:root idx) (:snapshot m))}
    file (cond-> {:file (relative (:root idx) file) :line line}
           (= kind :binding) (assoc :binding true)
           ((pack-kinds idx) kind) (assoc :pack kind))
    (contains? m :file) nil
    (:inline m) {:file (relative (:root idx) filename) :line row :end-line end-row :inline true}
    filename {:file (relative (:root idx) filename) :line row :end-line end-row :var (symbol (str ns) (str name))}))

(defn- data-key?
  "True when a pack whose entities are data keys gives the entity, and no
   pack of declared things does: a spec under a component's own key (as
   integrant configs are often specced) shapes the component, which stays a
   component."
  [idx e]
  (let [{data true declared false} (group-by #(boolean (:pack/data-keys? %)) (:packs idx))
        kinds-of #(set (mapcat :pack/kinds %))
        given (set (map :kind (:definitions e)))]
    (boolean (and (some (kinds-of data) given) (not (some (kinds-of declared) given))))))

(defn- references
  "[[prop dev-id verb depends?] ...] for every registry entity an entry names
   in its props: verb, what the index's relations say prop is (nil:
   untyped); depends?, whether the edge is a dependency (untyped, :depends,
   or a verb of its own with :depends true). Data keys are not references:
   `data-key` answers for them."
  [idx entry]
  (let [ids (:entities idx)
        ;; a pack's lookup tables name ids its other keys already refer to
        skip (set (mapcat :pack/not-references (:packs idx)))]
    (distinct
     (for [[k v] entry
           :when (not (skip k))
           x (tree-seq coll? seq v)
           :when (and (qualified-keyword? x) (contains? ids x) (not (data-key? idx (get ids x))))]
       (let [verb (get (:relations idx) k)]
         [k x verb (or (dependency? verb) (contains? (:depending idx) k))])))))

(defn- of-kinds
  "The entities some source of one of `kinds` gives."
  [idx kinds]
  (filter (fn [[_ e]] (some #(contains? kinds (:kind %)) (:definitions e))) (:entities idx)))

(defn- data-key-entities [idx]
  (filter #(data-key? idx (val %)) (:entities idx)))

(defn- inline-data-keys
  "Data keys the packs' entities define inline, with no entity of their own."
  [idx]
  (into #{} (mapcat #(when-let [f (:pack/inline-data-keys %)] (f (of-kinds idx (:pack/kinds %))))) (:packs idx)))

(defn contract-keys
  "The data keys an entry consumes and produces: the values of the keys the
   index's :dataflow lists (meta-source.edn's, and each pack's)."
  [idx entry]
  (let [{:keys [consumes produces]} (:dataflow idx)
        declared (fn [ks] (mapcat #(let [v (get entry %)] (when (coll? v) v)) ks))]
    {:consumes (set (declared consumes))
     :produces (set (declared produces))}))

;; =============================================================================
;; Questions
;; =============================================================================

(defn where
  "Where `id` is defined and implemented, with its merged entry.
   :definition is its primary source; :sources lists every source that gave
   it something (a registry file, a pack's form, a running process's
   snapshot) and which keys, with the props a pack read as code rather than
   data under :dropped, and :refers true on a place that only refers to it
   (a re-frame dispatch). :impl is the var carrying the meta key."
  [idx id]
  (when-let [e (get-in idx [:entities id])]
    {:dev-id id
     :definition (loc idx e)
     :impl (some->> (impl-of idx id) (loc idx))
     :sources (mapv (fn [d] (cond-> (assoc (loc idx d) :keys (:keys d))
                              (:derived d) (assoc :derived-by (:derived d))
                              (:dropped d) (assoc :dropped (:dropped d))
                              (:refers d) (assoc :refers true)))
                    (:definitions e))
     :entry (:entry e)}))

(defn- coverage-note [idx]
  ;; a var once, though a .cljc file defines it for each language
  (let [distinct-vars #(count (distinct (map (juxt :ns :name) %)))
        linked (distinct-vars (filter :dev-id (all-vars idx)))
        fns (distinct-vars (filter #(and (not (:private %)) ('#{clojure.core/defn cljs.core/defn} (:defined-by %)))
                                   (all-vars idx)))]
    {:linked-vars linked :public-fns fns
     :note (when (< 0 linked fns) "only linked vars are seen as entities; calls from unlinked code are listed but not their entities")}))

(defn uses
  "What refers to `id`: entries naming it in their props, and code calling
   its var."
  [idx id]
  (let [impl (impl-of idx id)
        var->id (into {} (for [[k [v]] (linked-vars idx)] [[(:ns v) (:name v)] k]))
        ranges (impl-ranges-in idx)
        caller (fn [c] (or (var->id [(:from c) (:from-var c)])
                           (when-not (:from-var c) (range-owner ranges (:filename c) (:row c)))))]
    {:dev-id id
     :referenced-by (vec (for [[other e] (sort-by key (:entities idx))
                               [prop x verb dep?] (references idx (:entry e))
                               :when (= x id)]
                           (cond-> {:dev-id other :via prop :definition (loc idx e)}
                             verb (assoc :verb verb)
                             (and dep? (not (dependency? verb))) (assoc :depends true)
                             (get-in idx [:untyped-relations prop]) (assoc :untyped (get-in idx [:untyped-relations prop])))))
     :called-from (vec (concat
                        (when (and impl (not (:inline impl)))
                          (for [c (mapcat :calls (vals (:code idx)))
                                :when (and (= (:to c) (:ns impl)) (= (:name c) (:name impl))
                                           (or (:from-var c) (caller c)))]
                            (cond-> {:file (relative (:root idx) (:filename c)) :line (:row c)}
                              (:from-var c) (assoc :var (symbol (str (:from c)) (str (:from-var c))))
                              (caller c) (assoc :dev-id (caller c)))))
                        ;; and where a :calls-by-id fn calls it by its id
                        (for [c (mapcat :id-calls (vals (:code idx)))
                              :when (and (= id (:id c)) (or (:from-var c) (caller c)))]
                          (cond-> {:by-id true :file (relative (:root idx) (:filename c)) :line (:row c)}
                            (:from-var c) (assoc :var (symbol (str (:from c)) (str (:from-var c))))
                            (caller c) (assoc :dev-id (caller c))))))
     :coverage (coverage-note idx)}))

(defn dependencies
  "The entities `id`'s entry names, with where each is defined, and :verb,
   what the key naming it means, when a source said (meta-source.edn's or a
   pack's :relations): one that isn't :depends is a relation, not a
   dependency, unless the row says :depends true too. :untyped, the pack
   whose :pack/untyped :relation made the key a relation, when no source
   gave it a verb."
  [idx id]
  (when-let [e (get-in idx [:entities id])]
    {:dev-id id
     :depends-on (vec (for [[prop x verb dep?] (references idx (:entry e))]
                        (cond-> {:dev-id x :via prop :definition (loc idx (get-in idx [:entities x]))}
                          verb (assoc :verb verb)
                          (and dep? (not (dependency? verb))) (assoc :depends true)
                          ;; a relation because no source types it and it is in
                          ;; that pack's :pack/untyped :relation vocabulary
                          (get-in idx [:untyped-relations prop]) (assoc :untyped (get-in idx [:untyped-relations prop])))))}))

(defn data-key
  "The entities producing (response) and consuming (context) data key `k`.
   When a pack shapes it: :shape, each pack's form and where it is written;
   :props, what sources other than the packs say about it (:data/privacy,
   say); :member-of, the schemas it is a key of."
  [idx k]
  (let [rows (for [[id e] (sort-by key (:entities idx))
                   :let [{:keys [consumes produces]} (contract-keys idx (:entry e))]]
               {:dev-id id :produces? (contains? produces k) :consumes? (contains? consumes k)
                :definition (loc idx e)})
        e (get-in idx [:entities k])
        own (when (and e (data-key? idx e)) (:entry e))
        vocabulary (or (:vocabulary idx) (into #{} (mapcat :pack/vocabulary) (:packs idx)))
        member-of (vec (for [[id s] (sort-by key (data-key-entities idx))
                             :when (some (fn [p] (when-let [m (:pack/members p)] (some #{k} (m (:entry s)))))
                                         (:packs idx))]
                         {:dev-id id :definition (loc idx s)}))]
    (cond-> {:data-key k
             :producers (vec (for [r rows :when (:produces? r)] (select-keys r [:dev-id :definition])))
             :consumers (vec (for [r rows :when (:consumes? r)] (select-keys r [:dev-id :definition])))}
      own (assoc :shape (vec (for [d (:definitions e)
                                   :let [p (pack-of idx (:kind d))]
                                   :when (and p (:pack/data-keys? p))]
                               ;; each source's own shape: two that conflict are left
                               ;; out of the merged entry, and both are shown here
                               (assoc (loc idx d) :form (when-let [f (:pack/shape p)] (f (or (:given d) own) (:kind d))))))
                 :props (into (sorted-map) (remove #(vocabulary (namespace (key %)))) own))
      (seq member-of) (assoc :member-of member-of))))

;; =============================================================================
;; Checks
;; =============================================================================

(defn- undeclared-calls
  "A var linked by the meta key calling another linked var whose entity its
   entry doesn't name. A var a pack links (an s/fdef's) declares no calls."
  [idx]
  (let [linked (for [[k [v]] (linked-vars idx)] [[(:ns v) (:name v)] k v])
        var->id (into {} (map (juxt first second)) linked)
        declaring (into {} (for [[nv k v] linked :when (not= :pack (:linked-by v))] [nv k]))
        ranges (impl-ranges-in idx)
        ;; the entity a call is made from: its var's, or the rows holding it
        from-of (fn [c] (or (declaring [(:from c) (:from-var c)])
                            (when-not (:from-var c) (range-owner ranges (:filename c) (:row c)))))]
    (concat
     (for [c (mapcat :calls (vals (:code idx)))
          :let [from (from-of c)
                to (var->id [(:to c) (:name c)])]
          :when (and from to (not= from to)
                     (not (some #(= to (second %)) (references idx (get-in idx [:entities from :entry])))))]
      {:severity :warning :problem :undeclared-call :dev-id from :calls to
       :file (relative (:root idx) (:filename c)) :line (:row c)})
    ;; and the calls by id (:calls-by-id): to an entity the index has
    (for [c (mapcat :id-calls (vals (:code idx)))
          :let [from (from-of c)
                to (:id c)]
          :when (and from (not= from to) (get-in idx [:entities to])
                     (not (some #(= to (second %)) (references idx (get-in idx [:entities from :entry])))))]
      {:severity :warning :problem :undeclared-call :dev-id from :calls to :by-id true
       :file (relative (:root idx) (:filename c)) :line (:row c)}))))

(defn- with-members
  "`ks` and, transitively, the keys the schemas among them are made of
   (an s/keys spec's keys, a malli :map's)."
  [idx ks]
  (let [members (fn [k] (when-let [e (get-in idx [:entities k])]
                          (mapcat #(when-let [m (:pack/members %)] (m (:entry e))) (:packs idx))))]
    (loop [seen (set ks) todo (seq ks)]
      (if-let [[k & more] todo]
        (let [new (remove seen (members k))]
          (recur (into seen new) (seq (concat more new))))
        seen))))

(defn- token-positions
  "{[row col] position} for each token of `text` (1-based, as clj-kondo
   counts): the form it is in (:list :vector :map :set, :rc for a reader
   conditional), its index there, the form's head symbol (a list's), the
   map key before it (a map's), and the same of the form around that one.
   Read by scanning: strings, comments, characters and #_ are skipped, and
   metadata and #_ don't count as an element."
  [^String text]
  (let [n (count text)
        delim? (fn [c] (or (Character/isWhitespace (char c)) (#{\, \( \) \[ \] \{ \} \" \;} c)))
        out (volatile! (transient {}))]
    (loop [i 0 row 1 col 1 stack ()]
      (if (>= i n)
        (persistent! @out)
        (let [c (.charAt text i)
              frame (first stack)
              ;; a finished element of the form on top: counted, unless a
              ;; ^meta or #_ before it said to skip it
              done (fn [stack tok]
                     (if-let [f (first stack)]
                       (if (pos? (:skip f 0))
                         (cons (update f :skip dec) (rest stack))
                         (cons (cond-> (update f :idx inc)
                                 (and (= :list (:type f)) (zero? (:idx f)) (symbol? tok)) (assoc :head tok)
                                 (and (= :map (:type f)) (even? (:idx f))) (assoc :key tok))
                               (rest stack)))
                       stack))
              open (fn [type skip]
                     (cons {:type type :idx 0 :rc (= type :rc)
                            :parent (when frame (select-keys frame [:type :head :key :idx]))}
                           (drop skip stack)))]
          (cond
            (= c \newline) (recur (inc i) (inc row) 1 stack)
            (or (Character/isWhitespace c) (= c \,)) (recur (inc i) row (inc col) stack)
            (= c \;) (let [e (or (str/index-of text "\n" i) n)] (recur e row (+ col (- e i)) stack))
            (= c \") (let [e (loop [j (inc i)] (cond (>= j n) n (= \\ (.charAt text j)) (recur (+ j 2))
                                                     (= \" (.charAt text j)) (inc j) :else (recur (inc j))))
                           s (subs text i e) nl (count (filter #{\newline} s))]
                       (recur e (+ row nl) (if (pos? nl) (- (count s) (str/last-index-of s "\n")) (+ col (count s)))
                              (done stack nil)))
            (= c \\) (let [e (loop [j (+ i 2)] (if (and (< j n) (not (delim? (.charAt text j)))) (recur (inc j)) j))]
                       (recur e row (+ col (- e i)) (done stack nil)))
            (#{\( \[ \{} c) (recur (inc i) row (inc col) (open ({\( :list \[ :vector \{ :map} c) 0))
            (#{\) \] \}} c) (recur (inc i) row (inc col) (done (rest stack) nil))
            (= c \^) (recur (inc i) row (inc col) (cons (update (or frame {:type :top :idx 0}) :skip (fnil inc 0)) (rest stack)))
            (#{\' \` \~ \@} c) (recur (inc i) row (inc col) stack)
            (= c \#) (let [d (when (< (inc i) n) (.charAt text (inc i)))]
                       (case d
                         \{ (recur (+ i 2) row (+ col 2) (open :set 0))
                         \( (recur (+ i 2) row (+ col 2) (open :list 0))
                         \_ (recur (+ i 2) row (+ col 2) (cons (update (or frame {:type :top :idx 0}) :skip (fnil inc 0)) (rest stack)))
                         \? (let [j (if (= \@ (.charAt text (+ i 2))) (+ i 3) (+ i 2))]
                              (recur (inc j) row (+ col (- (inc j) i)) (open :rc 0)))
                         \" (recur (inc i) row (inc col) stack) ; a regex: the string after it
                         ;; #' #inst #:ns{..}: a prefix, the form after it is the element
                         (let [e (loop [j (inc i)] (if (and (< j n) (not (delim? (.charAt text j)))) (recur (inc j)) j))]
                           (recur e row (+ col (- e i)) stack))))
            :else
            (let [e (loop [j i] (if (and (< j n) (not (delim? (.charAt text j)))) (recur (inc j)) j))
                  s (subs text i e)
                  tok (cond (str/starts-with? s ":") (keyword (str/replace s #"^:+" ""))
                            (re-matches #"[-+]?\d.*" s) nil
                            :else (symbol s))]
              (when frame
                (vswap! out assoc! [row col] (assoc (select-keys frame [:type :idx :head :key :rc :parent]) :token tok)))
              (recur e row (+ col (- e i)) (done stack tok)))))))))

(def ^:private key-fns
  "Fns whose keyword arguments are keys of the map they take."
  '#{get get-in assoc assoc-in dissoc update update-in contains? find select-keys
     -> ->> some-> some->> cond-> cond->> doto})

(defn- key-fn? [head]
  (and (symbol? head)
       (contains? key-fns (if (#{"clojure.core" "cljs.core"} (namespace head)) (symbol (name head)) head))))

(defn- key-position?
  "Whether a keyword at `pos` (from token-positions) is in a key's place:
   (:k m), a key fn's argument, a map's key, {:keys [..]}, {sym :k}. A
   positional argument of any other call, or a map's value after a keyword
   key, holds the keyword as a value: (fetch cache ::count), [::a ::b]
   passed along. Where it isn't known, it counts as a key."
  [pos]
  (let [{:keys [type idx head key rc parent]} pos
        keys-key? #(and (keyword? %) (= "keys" (name %)))]
    (case type
      nil true
      :list (or rc (zero? idx) (key-fn? head))
      :map (or (even? idx) (symbol? key))
      (:vector :set) (or (and (= :map (:type parent)) (keys-key? (:key parent)))
                         (and (= :list (:type parent)) (key-fn? (:head parent))))
      true)))

(defn- keys-outside-contract
  "Data keys a linked var mentions that are neither in what it consumes or
   produces nor in what an entity it names produces, nor (the keys of the
   schemas among those), leaving out keys written inside a call a pack's
   :pack/schema-call? says names a schema rather than reads a key (a
   clojure.spec or malli call, the schema pack says),
   and keywords passed as values: an argument of a call other than a key
   fn's (fetch cache ::count), a map's value (key-position?). Only keys that appear
   in some entity's contract, or that a pack shapes, count as data keys. A
   key the entry names anywhere (a component in its deps) is declared, and
   so is what an entity it names consumes, the input it is passed. A
   binding-only entity has declared no contract, so it has none to keep; nor
   has one whose contract a pack read as code (a context built by (into ..))."
  [idx]
  (let [contracts (into {} (for [[id e] (:entities idx)] [id (contract-keys idx (:entry e))]))
        ;; a call that names a schema rather than reading a key, as the
        ;; packs that know schemas say: (s/valid? ::order x)
        schema-call? (let [fs (keep :pack/schema-call? (:packs idx))
                           opts (pack-opts (:config idx))]
                       (fn [c] (some #(% c opts) fs)))
        data-keys (-> #{}
                      (into (mapcat (fn [{:keys [consumes produces]}] (concat consumes produces))) (vals contracts))
                      (into (map key) (data-key-entities idx))
                      (into (inline-data-keys idx)))
        positions (memoize (fn [f] (try (token-positions (slurp f)) (catch Exception _ {}))))
        dataflow-props (set (mapcat val (select-keys (:dataflow idx) [:consumes :produces])))]
    ;; each implementation: a linked var, or the rows a pack located (an
    ;; inline fn), whose keywords are those outside any var
    (for [[id v] (sort-by key (merge (update-vals (:impl-ranges idx) #(assoc % :inline true))
                                     (update-vals (linked-vars idx) first)))
          :let [defs (get-in idx [:entities id :definitions])
                entry (get-in idx [:entities id :entry])]
          :when (and (contains? (:entities idx) id)
                     (not (every? #(= :binding (:kind %)) defs))
                     ;; a contract written as code wasn't read: nothing to compare with
                     (not (some #(some dataflow-props (:dropped %)) defs)))
          :let [own (contracts id)
                ;; what the entities it names produce, and consume: the input it passes them
                via-deps (into #{} (mapcat #(let [c (contracts (second %))] (concat (:produces c) (:consumes c))))
                               (references idx entry))
                ;; a key the entry names anywhere: a component in its deps
                named (filter qualified-keyword? (tree-seq coll? seq (vals entry)))
                ;; a schema key in the contract stands for the keys it is made of
                allowed (into (with-members idx (into (into (:consumes own) (:produces own)) via-deps)) named)
                ;; inside a call naming a schema: no key read
                in-schema-call? (let [cs (filter schema-call? (get-in idx [:code (:filename v) :calls]))]
                                  (fn [{:keys [row col]}]
                                    (some #(and (:end-row %)
                                                (neg? (compare [(:row %) (:col %)] [row col]))
                                                (neg? (compare [row col] [(:end-row %) (:end-col %)])))
                                          cs)))
                candidates (->> (get-in idx [:code (:filename v) :keywords])
                                (filter (if (:inline v)
                                          #(and (nil? (:from-var %)) (:row %) (<= (:row v) (:row %) (:end-row v)))
                                          #(and (= (:from %) (:ns v)) (= (:from-var %) (:name v)))))
                                (remove in-schema-call?)
                                (filter #(let [k (keyword (str (:ns %)) (str (:name %)))]
                                           (and (data-keys k) (not (allowed k))))))
                ;; a keyword passed as a value, (fetch cache ::count), is not a key read
                outside (when (seq candidates)
                          (let [pos (positions (:filename v))]
                            (->> candidates
                                 (filter #(key-position? (get pos [(:row %) (:col %)])))
                                 (map #(keyword (str (:ns %)) (str (:name %))))
                                 distinct sort vec)))]
          :when (seq outside)]
      {:severity :info :problem :keys-outside-contract :dev-id id :keys outside
       :impl (loc idx v)})))

(defn- identity-problems
  "One id that two packs of declared things give (:id-in-several-packs,
   warning): a resolver and a component sharing a keyword are two things
   under one name. Schemas don't count: data keys are global, so a spec and
   a malli schema shaping one key are one entity, and a spec under a
   component's key is that component's shape. Nor does a pack that
   describes what others declare (:pack/describes?, atlas's registry
   describing an integrant component under its key), nor a place that
   only refers to an id."
  [idx]
  (let [kind->pack (into {} (for [p (:packs idx) k (:pack/kinds p)] [k p]))]
    (for [[id e] (sort-by key (:entities idx))
          :let [packs (distinct (keep #(kind->pack (:kind %)) (remove #(or (:runtime %) (:refers %) (:derived %)) (:definitions e))))]
          :when (> (count (remove #(or (:pack/data-keys? %) (:pack/describes? %)) packs)) 1)]
      {:severity :warning :problem :id-in-several-packs :dev-id id
       :packs (vec (sort (map :pack/id packs)))
       :definitions (vec (for [d (:definitions e) :when (and (kind->pack (:kind d)) (not (:runtime d)))] (loc idx d)))})))

(defn- runtime-problems
  "Where a pack's runtime snapshot and the code differ:
   - :runtime-disagrees (warning): the pack's :pack/runtime-diff between what
     the code says and what the running process registered.
     :changed-since-snapshot is true when the file changed after the
     snapshot was written, so the snapshot may be the stale side;
   - :not-in-runtime (info): defined in the code, not registered in the
     running process: unused, or a registration forgotten;
   - :runtime-only (info): registered in the running process, in no file
     the pack read: built as a value, generated, or in code not indexed."
  [idx]
  (for [{:keys [pack-id kind written ids] :as snap} (:pack-snapshots idx)
        :let [pack (first (filter #(= pack-id (:pack/id %)) (:packs idx)))
              diff (:pack/runtime-diff pack)
              snapshot (relative (:root idx) (:file snap))]
        :let [compared (or (:pack/runtime-kinds pack) #{kind})]
        [id e] (sort-by key (:entities idx))
        :let [code-defs (filter #(and (compared (:kind %)) (not (:runtime %)) (not (:derived %))) (:definitions e))
              runtime (:runtime e)]
        p (cond
            (and (seq code-defs) (not (contains? ids id)))
            [{:severity :info :problem :not-in-runtime :dev-id id :pack kind :definition (loc idx e)
              :snapshot snapshot :snapshot-as-of (instant written)}]
            (and runtime (empty? code-defs) (= pack-id (:pack-id runtime)))
            [{:severity :info :problem :runtime-only :dev-id id :pack kind :snapshot snapshot
              :snapshot-as-of (instant written)}]
            (and runtime (seq code-defs) diff)
            (when-let [d (diff (:entry e) (:entry runtime))]
              (let [changed (some #(when-let [t (get (:stamps idx) (:file %))] (> t (or written 0))) code-defs)]
                [{:severity :warning :problem :runtime-disagrees :dev-id id :pack kind :diff d
                  :definition (loc idx e) :snapshot snapshot :snapshot-as-of (instant written)
                  :changed-since-snapshot (boolean changed)}])))]
    p))

(defn- pack-problems
  "Each enabled pack's :pack/checks, the forms a pack found but couldn't
   read (:pack-form-not-read, info), and where its runtime snapshot and the
   code differ."
  [idx]
  (let [vars (into #{} (map #(symbol (str (:ns %)) (str (:name %)))) (all-vars idx))
        nses (into #{} (map #(str (:ns %))) (all-vars idx))
        view {:entities (:entities idx)
              :opts (pack-opts (:config idx))
              :of-kinds #(of-kinds idx %)
              :data-key? #(data-key? idx %)
              :loc #(loc idx %)
              :flow #(contract-keys idx %)
              ;; true or false for a var in a namespace the analysis read, nil otherwise
              :var-defined? #(when (nses (namespace %)) (contains? vars %))
              ;; the namespaces the analysis read: the project's own
              :namespaces nses
              ;; where the var implementing an id is, or nil
              :impl #(some->> (impl-of idx %) (loc idx))
              ;; the pack whose :pack/id-key linked that var, or nil
              :linked-by #(:linked-by-pack (impl-of idx %))
              ;; how many forms of a kind a pack found and couldn't read
              :not-read (let [n (frequencies (for [{:keys [pack-results]} (vals (:code idx)) [_ rs] pack-results r rs :when (:skipped r)] (:kind r)))]
                          #(get n % 0))
              ;; those forms, and the data files a pack couldn't read: each
              ;; result as the pack gave it, with its :file relative to the root
              :skipped (let [by-kind (group-by :kind (for [r (concat (for [[f {:keys [pack-results]}] (sort-by key (:code idx))
                                                                          [_ rs] (sort-by key pack-results)
                                                                          r rs]
                                                                      (assoc r :file f))
                                                                    (:pack-data-results idx))
                                                           :when (:skipped r)]
                                                       (update r :file #(some->> % (relative (:root idx))))))]
                         #(get by-kind % []))}]
    (concat
     (mapcat #(when-let [c (:pack/checks %)] (c view)) (:packs idx))
     ;; a form not read; one a pack says breaks its pattern (docs/pattern.md),
     ;; when the project asks for it (:pattern true in the pack's options), is
     ;; :off-pattern instead
     ;; a finding a pack made reading its data: something the library itself
     ;; rejects when it loads it (an Overarch element with no id)
     (for [{:keys [file row kind problem] :as r} (:pack-data-results idx)
           :when problem]
       (merge (dissoc r :file :row :kind) {:pack kind :file (relative (:root idx) file) :line row}))
     (for [{:keys [file row kind skipped pattern]} (concat (for [[f {:keys [pack-results]}] (sort-by key (:code idx))
                                                                 [_ results] (sort-by key pack-results)
                                                                 r results]
                                                             (assoc r :file f))
                                                           (:pack-data-results idx))
           :when skipped
           :let [p (pack-of idx kind)
                 on? (and pattern (some #(get-in (:config idx) [:packs % :pattern]) (:pack/config-keys p)))]]
       (if on?
         {:severity :info :problem :off-pattern :pattern pattern :pack kind :lost skipped
          :file (relative (:root idx) file) :line row}
         {:severity :info :problem :pack-form-not-read :pack kind :reason skipped
          :file (relative (:root idx) file) :line row}))
     (identity-problems idx)
     (runtime-problems idx)
     ;; the pattern across packs (docs/pattern.md, I5 and R4): an edge that
     ;; isn't exact, as the packs involved name it (:pack/inexact), when one
     ;; of them is asked for its pattern
     (when (some #(get-in (:config idx) [:packs % :pattern]) (mapcat :pack/config-keys (:packs idx)))
       (let [{:keys [inexact]} (edges idx)
             by (group-by (juxt :pattern :at) (for [[r rs] inexact x rs] (assoc x :route r)))
             named (into {} (for [p (:packs idx) [_ n] (:pack/inexact p)] [(:pattern n) n]))
             asked? (fn [ids] (some #(get-in (:config idx) [:packs % :pattern])
                                    (for [id ids d (get-in idx [:entities id :definitions])
                                          k (:pack/config-keys (pack-of idx (:kind d)))]
                                      k)))]
         (for [[[pattern at] xs] (sort-by (comp pr-str key) by)
               :let [routes (vec (sort (distinct (map :route xs))))]
               :when (asked? (cons at routes))]
           (cond-> {:severity :info :problem :off-pattern :pattern pattern :dev-id at
                    :routes routes
                    :lost (:lost (or (named pattern) {:lost (inexact-fallback pattern)}))
                    :definition (loc idx (get-in idx [:entities at]))}
             (:holds (first xs)) (assoc :holds (:holds (first xs))))))))))
(defn- relations-view
  "The relations rules and queries follow, each once for the whole index."
  [idx]
  (let [entities (sort-by key (:entities idx))
        contracts (into {} (for [[id e] entities] [id (contract-keys idx (:entry e))]))
        by-contract (fn [k] (reduce (fn [m [id c]] (reduce #(update %1 %2 (fnil conj []) id) m (get c k)))
                                    {} (sort-by key contracts)))
        consumers (by-contract :consumes)
        producers (by-contract :produces)
        {:keys [calls provided-by given inexact]} (edges idx)
        deps (depends-on idx)
        reverse-of (fn [m] (reduce (fn [r [from tos]] (reduce #(update %1 %2 (fnil conj #{}) from) r tos)) {} m))
        ;; the same graph with only what a source said is a dependency: a
        ;; rule that holds only through an untyped key isn't answered
        untyped (untyped-edges idx)
        declared-deps (when (seq untyped) (depends-on idx true))
        declared-rdeps (when declared-deps (reverse-of declared-deps))
        called-by (reverse-of calls)
        provides (reverse-of provided-by)
        rdeps (reverse-of deps)
        ;; {verb {id #{id}}}: what each entity's typed keys name
        by-verb (reduce (fn [m [id e]]
                          (reduce (fn [m [_ x verb]] (if verb (update-in m [verb id] (fnil conj #{}) x) m))
                                  m (references idx (:entry e))))
                        {} entities)
        rev-by-verb (update-vals by-verb reverse-of)
        ;; keys whose sources give several verbs, and so are untyped: what
        ;; follows them is a guess, which rules say rather than answer
        conflicted (into {} (for [p (:relations-problems idx) :when (= :conflicting-relations (:problem p))]
                              [(:property p) (set (keys (:verbs p)))]))
        own-conflicts (into {} (for [[id e] entities
                                     :let [rs (for [[k vs] conflicted :when (contains? (:entry e) k)]
                                                {:relation k :verbs vs :at id})]
                                     :when (seq rs)]
                                 [id (set rs)]))
        naming-conflicts (reduce (fn [m [id e]]
                                   (reduce (fn [m [k vs]]
                                             (reduce #(update %1 %2 (fnil conj #{}) {:relation k :verbs vs :at id})
                                                     m (rules/names (:entry e) k)))
                                           m conflicted))
                                 {} entities)]
    {:entities (:entities idx)
     ;; what names an entity without being its id, as its pack resolves it
     :names (apply merge-with into {} (keep #(when-let [f (:pack/names %)] (f (:entities idx) (pack-opts (:config idx)))) (:packs idx)))
     :data-key? #(data-key? idx %)
     :loc #(loc idx %)
     :consumers #(get consumers %)
     :producers #(get producers %)
     ;; what its entry names, and what its pack resolves those names to
     :deps #(sort (get deps % #{}))
     :used-by #(sort (get rdeps % #{}))
     ;; when some key is untyped: :deps and :used-by without it, and which
     ;; untyped keys draw each edge ({id {id #{key}}})
     :declared (when declared-deps
                 {:deps #(sort (get declared-deps % #{}))
                  :used-by #(sort (get declared-rdeps % #{}))})
     :untyped-edges untyped
     ;; the verbs the index's relations declare, and each one's edges
     ;; a verb a conflicting claim gives is declared too: a rule following
     ;; it is unverifiable, not misread
     :verbs (into (set (vals (:relations idx))) (mapcat val conflicted))
     ;; the dataflow verbs relate an entry to its contract keys, data keys
     ;; included, as :consumers, :producers and `data-key` answer: a pack
     ;; making a key a data key doesn't take it out of what a rule sees
     :related (fn [verb id] (case verb
                              :consumes (sort (get-in contracts [id :consumes]))
                              :produces (sort (get-in contracts [id :produces]))
                              (sort (get-in by-verb [verb id] #{}))))
     :related-by (fn [verb id] (case verb
                                 :consumes (sort (get consumers id))
                                 :produces (sort (get producers id))
                                 (sort (get-in rev-by-verb [verb id] #{}))))
     :calls #(sort (get calls %))
     :called-by #(sort (get called-by %))
     :provided-by #(sort (get provided-by %))
     :provides #(sort (get provides %))
     ;; what :reaches follows for :provided-by: what it is handed
     :handed #(sort (get given % #{}))
     ;; why an entity's reach isn't exact (docs/pattern.md): rules over it
     ;; are unverifiable rather than passing
     :inexact #(not-empty (into (set (get inexact %)) (get own-conflicts %)))
     :inexact-all (fn [] (into (set (mapcat val inexact)) (mapcat val own-conflicts)))
     ;; a conflicted key in its own entry, and in the entries naming it by one
     :conflicted #(get own-conflicts %)
     :conflicted-naming #(get naming-conflicts %)}))

(defn- rule-findings
  "The project's own rules (meta-source.rules) over the index, and the
   rules files that couldn't be read."
  [idx]
  (let [view (relations-view idx)
        ;; answers that pass only because an untyped key counts as a
        ;; dependency: one info per key, naming them, so none is silent
        decided (group-by first (for [d (rules/untyped-decided view (:rules idx)) k (:keys d)]
                                  [k (dissoc d :keys)]))]
    (concat (for [p (:rules-problems idx)] (assoc p :severity :error))
            (rules/check view (:rules idx))
            (for [[k ds] (sort-by (comp str key) decided)
                  :let [at (first (for [[id e] (sort-by key (:entities idx)) :when (contains? (:entry e) k)] id))]]
              (cond-> {:severity :info :problem :untyped-decides-rules :property k
                       :decides (vec (sort-by (juxt (comp str :rule) (comp str :dev-id)) (map second ds)))}
                at (assoc :dev-id at :definition (loc idx (get-in idx [:entities at]))))))))

(defn reach
  "What `id` depends on, transitively, through `via` (default :deps, :calls
   and :provided-by): each reached entity with the path to it and where it
   is defined, nearest first."
  ([idx id] (reach idx id [:deps :calls :provided-by]))
  ([idx id via]
   (when (contains? (:entities idx) id)
     (let [view (relations-view idx)
           reached (vec (for [[r path] (sort-by (juxt (comp count val) key) (rules/reachable view via id))]
                          {:dev-id r :path path :definition (loc idx (get-in idx [:entities r]))}))
           ;; where the answer isn't exact, and why: off the pattern on the way
           not-exact (set (mapcat (:inexact view) (cons id (map :dev-id reached))))]
       (cond-> {:dev-id id :via (vec via) :reaches reached}
         (seq not-exact) (assoc :not-exact (vec (sort-by pr-str not-exact))))))))

(defn reached-by
  "What depends on `id`, transitively, through `via` (default :deps, :calls
   and :provided-by): the reverse of `reach`. Each with the path from it to
   `id` and where it is defined, nearest first: which routes break when a
   component changes."
  ([idx id] (reached-by idx id [:deps :calls :provided-by]))
  ([idx id via]
   (when (contains? (:entities idx) id)
     (let [view (relations-view idx)]
       {:dev-id id
        :via (vec via)
        :reached-by (vec (for [[r path] (sort-by (juxt (comp count val) key) (rules/reachers view via id))]
                           {:dev-id r :path path :definition (loc idx (get-in idx [:entities r]))}))}))))

(defn- in-lib?
  "Whether a finding is about a library's own code (:libs): it is located in
   a library's sources, or names an entity only a library defines."
  [idx]
  (let [dirs (map #(str (str/replace % #"/+$" "") "/") (get-in idx [:config :lib-src]))
        lib-file? (fn [f] (and f (let [f (relative (:root idx) (str f))] (some #(str/starts-with? f %) dirs))))
        lib-entity? (fn [id] (when-let [ds (seq (get-in idx [:entities id :definitions]))]
                               (every? #(lib-file? (:file %)) ds)))]
    (if (empty? dirs)
      (constantly false)
      (fn [f] (or (lib-file? (:file f)) (and (:dev-id f) (lib-entity? (:dev-id f))))))))

(defn- not-covered
  "What the index doesn't cover, said rather than passed over (info): the
   project's source files in a language it doesn't read, and each library
   declaring a system's structure (routes, a system) that the project calls
   and no enabled pack reads. What meta-source.edn's :not-covered lists
   (:languages, :libraries) the project knows of, and isn't said again."
  [idx]
  (let [covered (into #{} (mapcat :pack/covers) (:packs idx))
        {known-languages :languages known-libraries :libraries} (get-in idx [:config :not-covered])
        top-dirs (fn [paths] (->> paths
                                  (map #(let [parts (str/split % #"/")] (str/join "/" (take 2 (butlast parts)))))
                                  frequencies (sort-by (comp - val)) (take 3) (mapv key)))]
    (concat
     (for [[lang paths] (:other-sources idx)
           :when (not (some #{lang} known-languages))]
       {:severity :info :problem :not-covered :language lang :files (count paths)
        :dirs (top-dirs paths) :reason (str lang " sources aren't read")})
     (for [{:keys [library holds nses]} no-pack-libraries
           :when (and (not-any? covered nses) (not (some #{library} known-libraries)))
           :let [files (sort (distinct (for [[f {:keys [calls]}] (:code idx)
                                             c calls
                                             :when (nses (symbol (str (:to c))))]
                                         (relative (:root idx) f))))]
           :when (seq files)]
       {:severity :info :problem :not-covered :library library :files (vec files)
        :reason (str "the project calls " library ", whose " holds " no pack reads")}))))

(defn check
  "Where code and registry files disagree, most severe first. What is found
   in a library's own code (:libs) is the library's, and left out."
  [idx]
  (let [linked (linked-vars idx)
        lib? (in-lib? idx)]
    ;; sort-by is stable: findings of one kind keep their order
    (vec (sort-by #(get {:error 0 :warning 1} (:severity %) 2)
                  (remove lib?
                  (concat
          (for [p (:read-problems idx)] (assoc p :severity :error))
          (:relations-problems idx)
          (for [[id vs] linked :when (> (count vs) 1)]
            {:severity :error :problem :dev-id-on-several-vars :dev-id id :vars (mapv #(loc idx %) vs)})
          ;; identity declared, nothing said about it yet: valid, unless a
          ;; pack's own meta key linked it, which makes it that pack's to report
          (for [[id e] (sort-by key (:entities idx))
                :when (and (every? #(= :binding (:kind %)) (:definitions e))
                           (not (:linked-by-pack (impl-of idx id))))]
            {:severity :info :problem :binding-only :dev-id id :impl (loc idx (impl-of idx id))})
          (undeclared-calls idx)
          (keys-outside-contract idx)
          (pack-problems idx)
          (rule-findings idx)
          (not-covered idx)))))))

(defn summary [idx]
  (let [kinds (frequencies (for [[_ e] (:entities idx)] (:kind e)))]
    {:entities (count (:entities idx))
     :entities-by-source (into (sorted-map) kinds)
     :packs (let [rs (concat (for [{:keys [pack-results]} (vals (:code idx)) [_ results] pack-results r results] r)
                             (:pack-data-results idx))]
              (into (sorted-map) (for [[kind rs] (group-by :kind rs)]
                                   [kind {:read (count (filter :dev-id rs)) :not-read (count (filter :skipped rs))}])))
     :pack-snapshots (into (sorted-map) (for [{:keys [kind file written ids]} (:pack-snapshots idx)]
                                          [kind {:file (relative (:root idx) file) :as-of (instant written) :entities (count ids)}]))
     :source-files (count (:code idx))
     :analysed-now (:analysed idx)
     :coverage (cond-> (dissoc (coverage-note idx) :note)
                 (seq (:rules idx)) (assoc :rules (rules/tally (relations-view idx) (:rules idx))))}))
