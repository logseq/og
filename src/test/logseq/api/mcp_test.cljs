(ns logseq.api.mcp-test
  (:require [cljs.test :refer [deftest is testing use-fixtures]]
            [frontend.date :as date]
            [frontend.db :as db]
            [frontend.db.model :as db-model]
            [frontend.fs :as fs]
            [frontend.state :as state]
            [frontend.test.helper :as test-helper :include-macros true
             :refer [deftest-async load-test-files]]
            [frontend.util :as util]
            [logseq.api.mcp :as mcp]
            [promesa.core :as p]))

(use-fixtures :each
  {:before (fn []
             (test-helper/start-test-db!)
             (state/set-current-repo! test-helper/test-db))
   :after (fn []
            (state/set-current-repo! nil)
            (test-helper/destroy-test-db!))})

(defn- file
  [path & lines]
  {:file/path path
   :file/content (apply str (interpose "\n" lines))})

(defn- load-graph!
  []
  (load-test-files
   [(file "pages/tagged.md"
          "tags:: book"
          ""
          "- reads #alpha, see [[beta]]"
          "\t- and #[[two words]]"
          "- `#in-code` #empty #nofile #nick")
    (file "pages/aliased.md" "tags:: books" "" "- a")
    (file "pages/book.md" "alias:: books" "" "- about books")
    (file "pages/mention.md" "- only mentions #book")
    (file "pages/alpha.md" "- #gamma")
    (file "pages/beta.md" "- b")
    (file "pages/two words.md" "- w")
    (file "pages/in-code.md" "- c")
    (file "pages/gamma.md" "- back to #tagged and #alpha")
    (file "pages/empty.md" "- " "- ")
    (file "pages/real.md" "alias:: nick" "" "- the real page")
    (file "journals/2026_11_30.md" "- today #alpha")]))

(defn- summary
  [result]
  (mapv (juxt :name :depth) (:pages result)))

(deftest search-tag-matches-page-property-only
  (load-graph!)
  (testing "pages tagged through the tag or its alias, not inline mentions"
    (is (= [["aliased" 0] ["tagged" 0]]
           (summary (mcp/search-tag "book" {})))))
  (testing "accepts # and [[ ]] around the name"
    (is (= (summary (mcp/search-tag "book" {}))
           (summary (mcp/search-tag "#[[Book]]" {})))))
  (testing "unknown tag"
    (is (= [] (:pages (mcp/search-tag "nothing-here" {}))))))

(deftest search-tag-follows-hashtags
  (load-graph!)
  (testing "one level: # links only, skipping code, blank and missing pages, resolving aliases"
    (is (= [["aliased" 0] ["tagged" 0] ["alpha" 1] ["two words" 1] ["real" 1]]
           (summary (mcp/search-tag "book" {:depth 1})))))
  (testing "deeper levels list every page once"
    (is (= [["aliased" 0] ["tagged" 0] ["alpha" 1] ["two words" 1] ["real" 1] ["gamma" 2]]
           (summary (mcp/search-tag "book" {:depth 5})))))
  (testing "result carries content and path"
    (let [page (first (:pages (mcp/search-tag "book" {})))]
      (is (= "tags:: books\n\n- a" (:content page)))
      (is (re-find #"pages/aliased\.md$" (:path page))))))

(deftest hashtag-in-page-property-is-followed
  (load-test-files [(file "pages/one.md" "tags:: #topic" "" "- x")
                    (file "pages/topic.md" "- the topic")])
  (is (= [["one" 0] ["topic" 1]]
         (summary (mcp/search-tag "topic" {:depth 1})))))

(deftest read-budget
  (load-graph!)
  (let [result (mcp/search-tag "book" {:depth 1 :maxChars 1})]
    (is (= [["aliased" 0]] (summary result)))
    (is (= ["tagged" "alpha" "two words" "real"] (mapv :name (:omitted result))))
    (is (not-any? :content (:omitted result)))))

(deftest journal-by-date
  (load-graph!)
  (is (= [0 1 2]
         (mapv :depth (:pages (mcp/journal "2026-11-30" {:depth 2})))))
  (is (= "- today #alpha"
         (:content (first (:pages (mcp/journal "2026-11-30" {}))))))
  (is (= [] (:pages (mcp/journal "2020-01-01" {}))))
  (is (thrown-with-msg? js/Error #"YYYY-MM-DD" (mcp/journal "11/30/2026" {}))))

(defn- today-tree
  "Today's journal as nested [content children] pairs"
  []
  (let [page (db/entity [:block/name (util/page-name-sanity-lc (date/today))])]
    (letfn [(walk [parent]
              (mapv (fn [block] [(:block/content block) (walk block)])
                    (db-model/sort-by-left (:block/_parent parent) parent)))]
      (walk page))))

(deftest append-to-new-journal
  (mcp/append-to-today [{:content "first" :children [{:content "child #alpha"
                                                      :children [{:content "grandchild"}]}]}
                        {:content "second"}])
  (is (= [["first" [["child #alpha" [["grandchild" []]]]]]
          ["second" []]]
         (today-tree))
      "creates the journal without leaving an empty block")
  (mcp/append-to-today [{:content "third\nwith a second line"}
                        {:content "```\n- not a bullet\n```"}])
  (is (= ["first" "second" "third\nwith a second line" "```\n- not a bullet\n```"]
         (mapv first (today-tree))))
  (is (some #(= "alpha" (:block/name (db/entity (:db/id %))))
            (mapcat :block/refs (db-model/get-page-blocks-no-cache
                                 (util/page-name-sanity-lc (date/today)))))
      "links in appended blocks are indexed"))

(deftest append-rejects-bad-input
  (doseq [blocks [[]
                  [{:content " "}]
                  [{:content "a\n- b"}]
                  [{:content "a\n## b"}]
                  [{:content "ok" :children [{:content "a\n\t- b"}]}]
                  [{:content "ok" :children "no"}]]]
    (is (thrown? js/Error (mcp/append-to-today blocks)) (pr-str blocks)))
  (is (nil? (db/entity [:block/name (util/page-name-sanity-lc (date/today))]))
      "nothing is created when the input is rejected"))

(deftest new-page-checks
  (load-graph!)
  (is (= "Fresh/Page" (mcp/check-new-page " [[Fresh/Page]] " "- x")))
  (is (= "nofile" (mcp/check-new-page "nofile" "- x"))
      "a page that is only referenced can be created")
  (doseq [[title content message]
          [["tagged" "- x" #"already exists"]
           ["Tagged" "- x" #"already exists"]
           ["nick" "- x" #"alias"]
           ["new" "  " #"content"]
           ["" "- x" #"name is required"]
           ["Nov 30th, 2026" "- x" #"journal"]
           ["new" "title:: other\n\n- x" #"title property"]
           ["new" "- title:: other" #"title property"]
           ["new" "---\ntitle: other\n---\n- x" #"title property"]]]
    (is (thrown-with-msg? js/Error message (mcp/check-new-page title content))
        (pr-str title content))))

(deftest-async create-page-writes-the-file-and-loads-it
  (let [disk (atom {})
        content "tags:: made\n\n- hello"]
    ;; set explicitly, other test namespaces leave their own config behind
    (state/set-config! test-helper/test-db {:file/name-format :triple-lowbar})
    (test-helper/with-reset reset
      [fs/file-exists? (fn [_dir path] (p/resolved (contains? @disk path)))
       fs/write-plain-text-file! (fn [_repo _dir path content _opts]
                                   (swap! disk assoc path content)
                                   (p/resolved nil))]
      (-> (p/let [result (mcp/<create-page "Area/New Page" content)
                  _ (is (= {"pages/Area___New Page.md" content} @disk))
                  _ (is (= "Area/New Page" (:page result)))
                  _ (is (= [["Area/New Page" 0]] (summary (mcp/search-tag "made" {})))
                        "the new page is in the db")
                  _ (reset! disk {"pages/other.md" "- already on disk"})
                  error (p/catch (mcp/<create-page "other" "- x") ex-message)]
            (is (re-find #"File already exists" error))
            (is (= {"pages/other.md" "- already on disk"} @disk)))
          (p/finally (fn []
                       (reset)
                       (state/set-config! test-helper/test-db nil)))))))

(deftest-async api-boundary-takes-and-returns-js
  (p/let [appended (mcp/api-append-to-today
                    #js [#js {:content "a" :children #js [#js {:content "b"}]}])
          _ (is (= (date/today) (aget appended "page")))
          _ (is (= [["a" [["b" []]]]] (today-tree)))
          failed (mcp/api-journal "yesterday" js/undefined)]
    (is (re-find #"YYYY-MM-DD" (aget failed "error")))))
