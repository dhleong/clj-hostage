(ns hostage.flow
  (:require
   [babashka.cli :as cli]
   [babashka.process :as process]
   [clojure.string :as str]
   [hostage.expect :refer [assertion-message]]
   [hostage.reporter.append-only :as append-only]
   [hostage.reporter.proto :as reporter]
   [hostage.state :refer [*debug* *dry-run?* *env* *task-stack*]]))

(declare run-step)

(def default-execution-state {::cleanup-tasks []
                              ::summaries []})

(defn enqueue-cleanup-task [f]
  (when-let [state-atom (::state *env*)]
    (swap! state-atom update ::cleanup-tasks conj f)))

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defn summary [& parts]
  (when-let [state-atom (::state *env*)]
    (swap! state-atom update ::summaries conj parts)))

(defn perform-cleanup
  ([] (perform-cleanup (::state *env*)))
  ([execution-state]
   (swap! execution-state
          (fn [{::keys [cleanup-tasks] :as state}]
            (when (seq cleanup-tasks)
              (run-step {:name "Cleanup!"}
                        (fn []
                          (doseq [task cleanup-tasks]
                            (task)))))

            (update state dissoc ::cleanup-tasks)))))

(defn perform-summary
  ([] (perform-summary (::state *env*)))
  ([execution-state]
   (swap! execution-state
          (fn [{::keys [summaries] :as state}]
            (when (seq summaries)
              (doseq [summary summaries]
                (apply println summary)))

            (update state dissoc ::summaries)))))

(defn extract-disabled-tags [args]
  (let [prefix "--skip-"]
    (->> args
         (filter #(str/starts-with? % prefix))
         (map #(keyword (subs % (count prefix))))
         (into #{}))))

(defn extract-allowed-steps [args]
  (let [{:keys [allow]} (cli/parse-opts args {:coerce {:allow []}})]
    (when (seq allow)
      (into #{} allow))))

(defn extract-reporter [_args]
  ; TODO: Other reporters?
  (append-only/create *out* *err*))

(defmacro execute [opts & body]
  `(binding [*env* ~opts
             *debug* (:debug ~opts)
             *dry-run?* (:dry-run? ~opts)]
     (try
       (reporter/begin (:reporter *env*))

       ~@body

       (perform-cleanup)
       (reporter/end (:reporter *env*))

       (perform-summary)
       (catch Throwable e#
         (let [msg# (assertion-message e#)]
           (if (and msg# (not *debug*))
             (println "[ERROR] " msg#)
             (.printStackTrace e#))
           (System/exit 1))))))

(defn build-env-from-args [args]
  {:debug (some #{"--debug"} args)
   :dry-run? (when (some #{"--dry-run"} args)
               "dry-run")
   :disabled-tags (extract-disabled-tags args)
   :allowed-steps (extract-allowed-steps args)
   :reporter (extract-reporter args)
   :warn-on-expect? (some #{"--warn-on-expect"} args)
   ::state (atom default-execution-state)})

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defmacro main [& body]
  `(do (defn ~'-main [& args#]
         (let [env# (build-env-from-args args#)]
           (execute env# ~@body)))

       (when (= *file* (System/getProperty "babashka.file"))
         (apply ~'-main *command-line-args*))))

(defn- allow-listed?
  "A step is allow-listed if its name or the name of any of its
   ancestors was specified via --allow.
   It is an error to call this function when nothing has been
   allow-listed (IE: --allow was not passed at all)"
  [opts]
  (let [allowed-step? (:allowed-steps *env*)
        _ (assert allowed-step?)]
    (or (allowed-step? (:name opts))
        (some allowed-step?
              (map :name *task-stack*)))))

(defn run-step [{:keys [always-run? tag] :as opts} f]
  (let [skip-reason (or (when (and *dry-run?* (not always-run?))
                          (or (when (string? *dry-run?*)
                                *dry-run?*)
                              "dry-run"))
                        ((:disabled-tags *env*) tag)
                        (when (and (:allowed-steps *env*)
                                   (not (allow-listed? opts)))
                          (str "Not in " (:allowed-steps *env*))))
        task-stack ((fnil conj []) *task-stack* opts)]
    (binding [*dry-run?* skip-reason
              *task-stack* task-stack]
      (reporter/begin-step (:reporter *env*) opts)
      (f)
      (reporter/end-step (:reporter *env*) opts))))

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defmacro with-step [name-or-opts & body]
  (let [opts (if (map? name-or-opts)
               name-or-opts
               {:name name-or-opts})]
    `(run-step ~opts (fn [] ~@body))))

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defmacro with-step-always [step-name & body]
  `(with-step {:name ~step-name :always-run? true}
     ~@body))

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defmacro with-output-suppressed [& body]
  (let [maybe-output-types (first body)
        output-types (cond
                       (set? maybe-output-types) maybe-output-types
                       (keyword? maybe-output-types) #{maybe-output-types})]
    `(binding [*env* (assoc *env* :suppress-output? ~(or output-types
                                                         #{:err :out}))]
       ~@(cond-> body
           output-types (next)))))

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defmacro when-check-throws [check-expression & body]
  `(let [dry-run?# *dry-run?*]
     (with-step {:name ~(str "when check throws: " check-expression)
                 :always-run? true}
       (try
         ~check-expression

         (catch Exception e#
           (binding [*dry-run?* dry-run?#]
             ~@body))))))

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defn shell [command & args]
  (let [opts {:name (str "shell: " (->> (into [command] args)
                                        (remove map?)
                                        (seq)))}
        shell-opts (when-some [suppress (:suppress-output? *env*)]
                     {:out (when (contains? suppress :out)
                             :string)
                      :err (when (contains? suppress :err)
                             :string)})]
    (run-step opts
              (fn shell-step []
                (when-not *dry-run?*
                  (apply process/shell shell-opts command args))

                ; Return true on "success" (above didn't throw)
                ; so it can be used in expect/truthy?
                true))))
