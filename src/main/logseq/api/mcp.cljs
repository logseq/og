(ns logseq.api.mcp
  "Renderer side of the MCP tools in electron.mcp-server: graph info, tag and
  journal reads that follow # links, and writes that go through the editor and
  file handlers."
  (:require [cljs-bean.core :as bean]
            [clojure.string :as string]
            [datascript.core :as d]
            [frontend.config :as config]
            [frontend.date :as date]
            [frontend.db :as db]
            [frontend.db.conn :as conn]
            [frontend.db.model :as db-model]
            [frontend.fs :as fs]
            [frontend.handler.editor :as editor-handler]
            [frontend.handler.file :as file-handler]
            [frontend.handler.page :as page-handler]
            [frontend.state :as state]
            [frontend.util :as util]
            [frontend.util.fs :as fs-util]
            [logseq.common.path :as path]
            [logseq.graph-parser.block :as gp-block]
            [logseq.graph-parser.mldoc :as gp-mldoc]
            [logseq.graph-parser.text :as text]
            [logseq.graph-parser.util :as gp-util]
            [promesa.core :as p]))

(def max-depth
  "Deepest # link expansion a caller can ask for"
  5)

(def default-max-chars
  "Default budget for the page contents of one read"
  30000)

(defn- fail!
  [message]
  (throw (js/Error. message)))

(defn- current-repo!
  []
  (let [repo (state/get-current-repo)]
    (when (or (nil? repo) (= repo config/local-repo))
      (fail! "No graph is open. Open a local graph in Logseq first."))
    repo))

(defn- clean-page-name
  "Accepts `name`, `#name`, `[[name]]` and `#[[name]]`"
  [s]
  (let [cleaned (when (string? s)
                  (-> (string/trim s)
                      (string/replace #"^#+" "")
                      (text/page-ref-un-brackets!)
                      (gp-util/remove-boundary-slashes)
                      (string/trim)))]
    (when (string/blank? cleaned)
      (fail! "A page name is required."))
    cleaned))

(defn graph-info
  "Where the open graph lives, for callers that edit its files directly"
  []
  (let [repo (current-repo!)]
    {:path (config/get-repo-dir repo)
     :pagesDirectory (config/get-pages-directory)
     :journalsDirectory (config/get-journals-directory)
     :preferredFormat (name (state/get-preferred-format))
     :todayJournal (date/today)}))

;; Reads
;; =====

(defn- blank-content?
  "True when a file holds nothing but empty bullets"
  [content]
  (string/blank? (string/replace (str content) #"(?m)^[ \t]*[-*]+[ \t]*\r?$" "")))

(defn- has-content?
  [page]
  (not (blank-content? (:file/content (:block/file page)))))

(defn- page->result
  [repo depth page-id]
  (let [page (db/entity repo page-id)
        file (:block/file page)]
    {:name (or (:block/original-name page) (:block/name page))
     :depth depth
     :path (some->> (:file/path file) (path/path-join (config/get-repo-dir repo)))
     :content (or (:file/content file) "")}))

(defn- hashtag-names
  "Names of the pages that `content` links to with #. [[Page refs]] don't count."
  [content format]
  (->> (gp-mldoc/->edn content (gp-mldoc/default-config format))
       (tree-seq coll? seq)
       ;; a property called Tag has the same head but a string as second item
       (filter #(and (vector? %) (= "Tag" (first %)) (sequential? (second %))))
       (keep gp-block/get-tag)
       (map text/page-ref-un-brackets!)
       (distinct)))

(defn- linked-page-id
  "Id of the page that `#page-name` leads to, if it has a non-blank file"
  [repo page-name]
  (let [page-name' (util/page-name-sanity-lc (db-model/get-redirect-page-name page-name))
        page (db/entity repo [:block/name page-name'])]
    (when (has-content? page)
      (:db/id page))))

(defn- linked-page-ids
  [repo {:keys [content path]}]
  (when path
    (->> (hashtag-names content (gp-util/get-format path))
         (keep #(linked-page-id repo %)))))

(defn- expand
  "Walks breadth first from `seed-ids`, following # links for `depth` levels.
  A page appears once, at the shallowest level that reaches it."
  [repo seed-ids depth]
  (loop [level (vec (distinct seed-ids))
         current 0
         seen (set seed-ids)
         pages []]
    (if (empty? level)
      pages
      (let [found (mapv #(page->result repo current %) level)
            next-level (if (< current depth)
                         (->> found
                              (mapcat #(linked-page-ids repo %))
                              (remove seen)
                              (distinct)
                              (vec))
                         [])]
        (recur next-level (inc current) (into seen next-level) (into pages found))))))

(defn- within-budget
  "Splits `pages` into those whose content fits in `max-chars` and the rest,
  which are listed without content. The first page is always kept."
  [pages max-chars]
  (loop [[page & more :as remaining] pages
         used 0
         kept []
         omitted []]
    (if (empty? remaining)
      {:pages kept :omitted omitted}
      (let [used' (+ used (count (:content page)))]
        (if (or (empty? kept) (<= used' max-chars))
          (recur more used' (conj kept page) omitted)
          (recur more used kept (conj omitted (dissoc page :content))))))))

(defn- read-pages
  [repo seed-ids {:keys [depth maxChars]}]
  (within-budget (expand repo seed-ids (if (number? depth)
                                         (-> depth (max 0) (min max-depth))
                                         0))
                 (if (and (number? maxChars) (pos? maxChars))
                   maxChars
                   default-max-chars)))

(defn search-tag
  "Pages whose page property `tags::` names `tag` or one of its aliases"
  [tag opts]
  (let [repo (current-repo!)
        tag-name (util/page-name-sanity-lc (clean-page-name tag))
        tag-ids (db-model/page-alias-set repo tag-name)
        seed-ids (when (seq tag-ids)
                   (->> (d/q '[:find ?name ?page
                               :in $ [?tag ...]
                               :where
                               [?page :block/tags ?tag]
                               [?page :block/name ?name]]
                             (conn/get-db repo)
                             tag-ids)
                        (sort-by first)
                        (map second)))]
    (assoc (read-pages repo seed-ids opts) :tag tag-name)))

(defn- date->journal-day
  [s]
  (if-let [[_ y m d] (and (string? s) (re-matches #"(\d{4})-(\d{2})-(\d{2})" s))]
    (js/parseInt (str y m d) 10)
    (fail! "date must look like YYYY-MM-DD.")))

(defn journal
  "The journal page of `date-string` (YYYY-MM-DD)"
  [date-string opts]
  (let [repo (current-repo!)
        day (date->journal-day date-string)
        ;; blocks carry :block/journal-day too, only pages have :block/name
        seed-ids (->> (d/q '[:find [?page ...]
                             :in $ ?day
                             :where
                             [?page :block/journal-day ?day]
                             [?page :block/name]]
                           (conn/get-db repo)
                           day)
                      (filter #(has-content? (db/entity repo %))))]
    (assoc (read-pages repo seed-ids opts) :date date-string)))

;; Writes
;; ======

(defn- single-block?
  "False when `content` would be parsed into more than one block"
  [content format]
  (->> (gp-mldoc/->edn (str (config/get-block-pattern format) " " content)
                       (gp-mldoc/default-config format))
       (filter (fn [[node]] (= "Heading" (first node))))
       (count)
       (= 1)))

(defn- check-block
  "Validates one {:content :children} node and its descendants"
  [format {:keys [content children] :as block}]
  (when-not (and (map? block) (string? content) (not (string/blank? content)))
    (fail! "Every block needs a non-blank content string."))
  (when-not (single-block? content format)
    (fail! (str "Block content must stay a single block, without bullet or heading lines inside. "
                "Put nested items in children: " (pr-str content))))
  (when-not (or (nil? children) (sequential? children))
    (fail! "children must be an array of blocks."))
  {:content content
   :children (mapv #(check-block format %) children)})

(defn- last-top-block
  [page]
  (some-> (:block/_parent page)
          (db-model/sort-by-left page)
          (last)))

(defn append-to-today
  "Appends the block trees in `blocks` to the end of today's journal"
  [blocks]
  (let [repo (current-repo!)
        title (date/today)
        page-name (util/page-name-sanity-lc title)
        get-page #(db/entity repo [:block/name page-name])
        format (or (:block/format (get-page)) (state/get-preferred-format))
        _ (when-not (and (sequential? blocks) (seq blocks))
            (fail! "blocks must be a non-empty array."))
        ;; check everything before the first write
        tree (mapv #(check-block format %) blocks)]
    (when-not (get-page)
      (page-handler/create! title {:redirect? false
                                   :split-namespace? false
                                   :create-first-block? false
                                   :journal? true}))
    (when-not (last-top-block (get-page))
      (editor-handler/api-insert-new-block! "" {:page page-name :edit-block? false}))
    (let [target (last-top-block (get-page))
          ;; Replacing the empty last block would also overwrite whatever the
          ;; editor holds, so only do it while nothing is being edited
          replace? (and (string/blank? (:block/content target))
                        (empty? (:block/_parent target))
                        (not (state/editing?)))]
      (editor-handler/insert-block-tree tree format
                                        {:target-block (db/pull (:db/id target))
                                         :sibling? true
                                         :skip-empty-target? (not replace?)
                                         :edit-last-block? false})
      {:page title})))

(defn- sets-title?
  [content]
  (boolean
   (or (re-find #"(?im)^(?:-[ \t]+)?title::" content)
       (re-find #"(?i)^---\r?\n(?:(?!---)[^\n]*\n)*?title[ \t]*:" content))))

(defn check-new-page
  "Validates a new page against the db and returns its cleaned up title"
  [title content]
  (let [repo (current-repo!)
        title' (clean-page-name title)
        page-name (util/page-name-sanity-lc title')
        page (db/entity repo [:block/name page-name])]
    (when-not (and (string? content) (not (string/blank? content)))
      (fail! "content must be a non-blank Markdown string."))
    (when (sets-title? content)
      (fail! "Remove the title property from content, the page is named by the title argument."))
    (when (date/valid-journal-title? title')
      (fail! "That title is a journal date. Use appendToTodayJournal, or edit the journal file."))
    (when (or (:block/file page)
              (and page (not (db-model/page-empty? repo (:db/id page)))))
      (fail! (str "Page already exists: " title')))
    (when-let [source (db-model/get-alias-source-page repo page-name)]
      (fail! (str title' " is an alias of the page " (:block/original-name source))))
    title'))

(defn <create-page
  "Writes a new Markdown page file and loads it into the db"
  [title content]
  (p/let [title' (check-new-page title content)
          repo (current-repo!)
          repo-dir (config/get-repo-dir repo)
          rpath (path/path-join (config/get-pages-directory)
                                (str (fs-util/file-name-sanity title') ".md"))
          exists? (fs/file-exists? repo-dir rpath)
          _ (when exists?
              (fail! (str "File already exists: " rpath)))
          _ (fs/write-plain-text-file! repo repo-dir rpath content {:skip-compare? true})
          ;; write-plain-text-file! only logs its errors
          written? (fs/file-exists? repo-dir rpath)
          _ (when-not written?
              (fail! (str "Failed to write " rpath)))]
    (file-handler/alter-file repo rpath content {:from-disk? true
                                                 :re-render-root? true})
    {:page title'
     :path (path/path-join repo-dir rpath)}))

;; API
;; ===

(defn- respond
  "Runs `f` and resolves to its result as JS. Failures resolve to {error}, as an
  Error object would not survive the trip to the main process."
  [f]
  (-> (js/Promise. (fn [resolve _reject] (resolve (f))))
      (p/then bean/->js)
      (p/catch (fn [e]
                 (js/console.error e)
                 #js {:error (or (ex-message e) (str e))}))))

(defn- ->clj
  [x]
  (js->clj x :keywordize-keys true))

(defn api-graph-info
  []
  (respond graph-info))

(defn api-search-tag
  [tag opts]
  (respond #(search-tag tag (->clj opts))))

(defn api-journal
  [date-string opts]
  (respond #(journal date-string (->clj opts))))

(defn api-append-to-today
  [blocks]
  (respond #(append-to-today (->clj blocks))))

(defn api-create-page
  [title content]
  (respond #(<create-page title content)))
