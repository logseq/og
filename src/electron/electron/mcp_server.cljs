(ns electron.mcp-server
  "MCP routes of the local API server. Each tool forwards to one renderer API
  method, implemented in logseq.api.mcp. Session handling follows upstream
  logseq/logseq 2.0.2."
  (:require ["@modelcontextprotocol/sdk/server/mcp.js" :refer [McpServer]]
            ["@modelcontextprotocol/sdk/server/streamableHttp.js" :refer [StreamableHTTPServerTransport]]
            ["@modelcontextprotocol/sdk/types.js" :refer [isInitializeRequest]]
            ["zod/v3" :as z] ;; zod 4 schemas don't work with the MCP SDK
            [electron.mcp-transport :as mcp-transport]
            [promesa.core :as p]))

;; Tools
;; =====

(defn- depth-schema []
  (-> (z/number)
      (.int)
      (.min 0)
      (.max 5)
      (.optional)
      (.describe "How many levels of #links to follow from the starting pages. Defaults to 0, only the starting pages. [[Page]] links are not followed.")))

(defn- max-chars-schema []
  (-> (z/number)
      (.int)
      (.positive)
      (.optional)
      (.describe "Budget for the total length of page contents, 30000 by default. Pages over it are listed under omitted, without content.")))

(defn- block-schema
  "Schema of one block with `levels` levels of children below it. Spelled out
  instead of recursive so that the JSON schema needs no $ref. Strict, so that
  children nested too deep are an error and not silently dropped."
  [levels]
  (-> (z/object
       (cond-> #js {:content (-> (z/string)
                                 (.describe "Text of one block in Logseq Markdown, without the leading bullet"))}
         (pos? levels)
         (doto (aset "children" (-> (z/array (block-schema (dec levels)))
                                    (.optional)
                                    (.describe "Blocks nested under this one"))))))
      (.strict)))

(defn- read-options
  "The options argument shared by the reading renderer methods"
  [args]
  #js {:depth (aget args "depth")
       :maxChars (aget args "maxChars")})

(def ^:private api-tools
  [{:name "getGraphInfo"
    :method "mcp_graph_info"
    :args (fn [_] #js [])
    :config #js {:title "Get Graph Info"
                 :description "Directory of the graph open in Logseq, its pages and journals folders, preferred format and today's journal title. Use it to edit page files directly."}}
   {:name "searchTag"
    :method "mcp_search_tag"
    :args (fn [args] #js [(aget args "tag") (read-options args)])
    :config #js {:title "Search Tag"
                 :description "All pages whose page property tags:: contains a tag (or an alias of it), with their file content and path. Inline #mentions don't make a page match. With depth, also returns the non-blank pages they link to with #."
                 :inputSchema #js {:tag (-> (z/string) (.describe "Tag name, with or without #"))
                                   :depth (depth-schema)
                                   :maxChars (max-chars-schema)}}}
   {:name "getJournal"
    :method "mcp_journal"
    :args (fn [args] #js [(aget args "date") (read-options args)])
    :config #js {:title "Get Journal"
                 :description "Content and path of the journal page of a date. With depth, also returns the non-blank pages it links to with #. pages is empty when there is no such journal."
                 :inputSchema #js {:date (-> (z/string) (.describe "YYYY-MM-DD"))
                                   :depth (depth-schema)
                                   :maxChars (max-chars-schema)}}}
   {:name "appendToTodayJournal"
    :method "mcp_append_to_today"
    :args (fn [args] #js [(aget args "blocks")])
    :config #js {:title "Append To Today's Journal"
                 :description "Appends blocks, each optionally with nested children, to the end of today's journal, creating the journal if needed. Never repeat a successful call."
                 :inputSchema #js {:blocks (-> (z/array (block-schema 5))
                                               (.min 1))}}}
   {:name "createPage"
    :method "mcp_create_page"
    :args (fn [args] #js [(aget args "title") (aget args "content")])
    :config #js {:title "Create Page"
                 :description "Creates a new page from a complete Markdown file. Fails if the page, its file or an alias of that name already exists, and for journal dates. To change an existing page, edit its file instead."
                 :inputSchema #js {:title (-> (z/string) (.describe "Page name, / separates namespaces"))
                                   :content (-> (z/string) (.describe "Logseq Markdown, preferably an outline of '- ' bullets, children indented with a tab. Page properties such as tags:: go in the first lines. No title:: property."))}}}])

(defn- text-response
  [text error?]
  #js {:content #js [#js {:type "text" :text text}]
       :isError error?})

(defn- call-tool
  "Calls the renderer method of a tool and turns the result into an MCP response"
  [api-fn {:keys [method args]} tool-args]
  (-> (p/let [body (api-fn method (args tool-args))]
        (if-let [error (and body (aget body "error"))]
          (text-response (str "API Error: " error) true)
          (text-response (js/JSON.stringify body) false)))
      (p/catch (fn [^js e]
                 (text-response (str "Unexpected API error: " (.-message e)) true)))))

(defn- create-mcp-server
  [api-fn]
  (let [^js mcp-server (McpServer. #js {:name "Logseq OG SE MCP Server"
                                        :version "0.1.0"})]
    (doseq [{:keys [config] :as tool} api-tools]
      (.registerTool mcp-server (:name tool) config (partial call-tool api-fn tool)))
    mcp-server))

;; Routes
;; ======
;; See https://modelcontextprotocol.io/specification/2025-03-26/basic/transports#streamable-http

;; transports by session id
(defonce ^:private *transports
  (atom {}))

(defn- session-id
  [^js req]
  (aget (.-headers req) "mcp-session-id"))

(defn handle-post-request
  [api-fn {:keys [host port]} ^js req ^js res]
  (let [sid (session-id req)
        existing (and sid (get @*transports sid))]
    (cond
      existing
      (mcp-transport/handle-request! existing req res (.-body req))

      (and (not sid) (isInitializeRequest (.-body req)))
      (let [*transport (atom nil)
            ^js transport (StreamableHTTPServerTransport.
                           #js {:sessionIdGenerator (comp str random-uuid)
                                :onsessioninitialized #(swap! *transports assoc % @*transport)
                                :enableDnsRebindingProtection true
                                :allowedHosts #js [(str host ":" port)]})
            ^js mcp-server (create-mcp-server api-fn)]
        (reset! *transport transport)
        (set! (.-onclose transport)
              #(swap! *transports dissoc (.-sessionId transport)))
        (p/do!
         (.connect mcp-server transport)
         (mcp-transport/handle-request! transport req res (.-body req))
         res))

      :else
      (-> res
          (.code 400)
          (.send #js {:jsonrpc "2.0"
                      :error #js {:code -32000
                                  :message "Bad Request: No valid session ID provided"}
                      :id nil})))))

(defn handle-get-request
  [^js req ^js res]
  (if-let [transport (get @*transports (session-id req))]
    (mcp-transport/handle-request! transport req res)
    (-> res (.code 400) (.send "Invalid or missing session ID"))))

(defn handle-delete-request
  [^js req ^js res]
  (if-let [^js transport (get @*transports (session-id req))]
    (do
      (.close transport)
      (-> res (.code 200) (.send #js {:ok true})))
    (-> res (.code 400) (.send "Invalid or missing session ID"))))
