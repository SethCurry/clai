(ns clai.agent.providers-test
  "Tests for provider selection: which provider serves a model name, and that a
  chat turn reaches the right provider client."
  (:require [clai.agent.providers :as providers]
            [clai.agent.providers.messages :as messages]
            [clai.agent.providers.ollama :as ollama]
            [clai.agent.providers.openrouter :as openrouter]
            [clai.agent.providers.protocol :as protocol]
            [clai.test-support :refer [quiet-logs]]
            [clojure.test :refer :all]))

(use-fixtures :once quiet-logs)

;; ---------------------------------------------------------------------------
;; Model names
;; ---------------------------------------------------------------------------

(deftest plain-model-names-use-the-default-provider
  (is (= {:provider :ollama :model "gemma3"}
         (providers/model-spec "gemma3" :ollama)))
  (is (= {:provider :openrouter :model "gemma3"}
         (providers/model-spec "gemma3" :openrouter)))
  (is (= {:provider :ollama :model "gemma3"}
         (providers/model-spec "gemma3" nil))
      "a nil default provider means Ollama"))

(deftest provider-prefixes-pin-the-provider
  (is (= {:provider :ollama :model "gemma3:7b"}
         (providers/model-spec "ollama:gemma3:7b" :openrouter))
      "the prefix beats the default, and the tag survives")
  (is (= {:provider :openrouter :model "gemma3:7b"}
         (providers/model-spec "openrouter:gemma3:7b" :ollama))
      "an OpenRouter id that happens to look like an Ollama tag")
  (is (= {:provider :ollama :model "hf.co/org/model"}
         (providers/model-spec "ollama:hf.co/org/model" :ollama))
      "an Ollama model whose name contains a slash can still be pinned"))

(deftest namespaced-model-ids-use-openrouter
  (is (= {:provider :openrouter :model "anthropic/claude-sonnet-4"}
         (providers/model-spec "anthropic/claude-sonnet-4" :ollama))))

(deftest ollama-tags-are-not-provider-prefixes
  (is (= {:provider :ollama :model "gemma3:7b"}
         (providers/model-spec "gemma3:7b" :ollama))))

(deftest provider-helpers
  (is (= [:ollama :openrouter] (providers/providers)))
  (is (providers/supported-provider? :openrouter))
  (is (providers/supported-provider? "openrouter"))
  (is (not (providers/supported-provider? :nope)))
  (is (= :openrouter (providers/provider-for-model "a/b" :ollama)))
  (is (= "a/b" (providers/model-name "openrouter:a/b" :ollama)))
  (is (= "gemma3" (providers/model-name "gemma3" :ollama))))

;; ---------------------------------------------------------------------------
;; Clients
;; ---------------------------------------------------------------------------

(def ^:private clients
  {:ollama     (ollama/make-client {:host "http://ollama.test"})
   :openrouter (openrouter/make-client {:api-key "sk-or-test"})})

(deftest make-clients-returns-both-providers
  (let [built (providers/make-clients {:ollama     {:host "http://x:1"}
                                       :openrouter {:api-key "k"}})]
    (is (= #{:ollama :openrouter} (set (keys built))))
    (is (= "http://x:1" (-> built :ollama :host)))
    (is (= "k" (-> built :openrouter :api-key)))))

(deftest make-client-rejects-unknown-providers
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown provider"
                        (providers/make-client :gemini {}))))

(deftest model-client-follows-the-model
  (is (= (get clients :ollama)
         (:client (providers/model-client clients "gemma3" :ollama))))
  (is (= (get clients :openrouter)
         (:client (providers/model-client clients "gemma3" :openrouter))))
  (is (= (get clients :openrouter)
         (:client (providers/model-client clients "openrouter:gemma3" :ollama)))
      "the prefix selects the provider, not the default")
  (is (= "gemma3"
         (:model (providers/model-client clients "openrouter:gemma3" :ollama)))
      "the provider prefix is stripped before the request"))

;; ---------------------------------------------------------------------------
;; Chat dispatch
;; ---------------------------------------------------------------------------

(deftest complete-sends-the-ollama-history-as-is
  (let [requests (atom [])]
    (with-redefs [ollama/chat
                  (fn [_client req]
                    (swap! requests conj req)
                    {:message {:role "assistant" :content "pong"}})]
      (is (= {:role "assistant" :content "pong"}
             (protocol/complete (:ollama clients)
                                {:model     "gemma3"
                                 :history   [{:role "user" :content "ping"}]
                                 :tools     []
                                 :chat-opts {:options {:temperature 0.5}}})))
      (is (= {:model    "gemma3"
              :messages [{:role "user" :content "ping"}]
              :stream   false
              :options  {:temperature 0.5}}
             (first @requests))))))

(deftest complete-converts-history-for-openrouter
  (let [requests (atom [])]
    (with-redefs [openrouter/chat
                  (fn [_client req]
                    (swap! requests conj req)
                    {:choices [{:message {:role    "assistant"
                                          :content "pong"}}]})]
      (is (= {:role "assistant" :content "pong"}
             (protocol/complete (:openrouter clients)
                                {:model     "anthropic/claude-sonnet-4"
                                 :history   [{:role    "assistant"
                                              :content ""
                                              :thinking "hmm"
                                              :tool_calls
                                              [{:id       "call-1"
                                                :function {:name "echo"
                                                           :arguments {:text "hi"}}}]}
                                             {:role         "tool"
                                              :name         "echo"
                                              :tool_call_id "call-1"
                                              :content      "echo:hi"}]
                                 :tools     [{:type "function"
                                              :function {:name "echo"}}]
                                 :chat-opts {:think true}})))
      (let [request (first @requests)]
        (is (= "anthropic/claude-sonnet-4" (:model request)))
        (is (= [{:role       "assistant"
                 :content    ""
                 :tool_calls [{:id       "call-1"
                               :type     "function"
                               :function {:name      "echo"
                                          :arguments "{\"text\":\"hi\"}"}}]}
                {:role         "tool"
                 :tool_call_id "call-1"
                 :content      "echo:hi"}]
               (:messages request))
            "history is converted into the OpenAI wire format")
        (is (= [{:type "function" :function {:name "echo"}}] (:tools request)))
        (is (= {:enabled true} (:reasoning request)))))))

(deftest chat-dispatches-on-the-client
  (with-redefs [ollama/chat     (fn [_ _] {:message {:role "assistant"
                                                     :content "ollama"}})
                openrouter/chat (fn [_ _] {:choices [{:message {:content "openrouter"}}]})]
    (is (= "ollama" (:content (protocol/complete (:ollama clients)
                                                 {:model "gemma3" :history []}))))
    (is (= "openrouter" (:content (protocol/complete (:openrouter clients)
                                                     {:model "a/b" :history []}))))))

(deftest unknown-clients-are-rejected
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not a provider client"
                        (protocol/chat {:provider :gemini} {:model "x"
                                                            :messages []}))))

;; ---------------------------------------------------------------------------
;; Message helpers
;; ---------------------------------------------------------------------------

(deftest tool-call-helpers-work-on-normalized-messages
  (let [call {:id       "call-1"
              :function {:name "echo" :arguments {:text "hi"}}}]
    (is (messages/has-tool-calls? {:tool_calls [call]}))
    (is (not (messages/has-tool-calls? {:content "hi"})))
    (is (= "call-1" (messages/tool-call-id call)))
    (is (= "echo" (messages/tool-call-name call)))
    (is (= "echo {:text \"hi\"}" (messages/tool-call-title call)))
    (is (= "failed" (messages/tool-result-status "Error: nope")))
    (is (= "completed" (messages/tool-result-status "ok")))))

;; ---------------------------------------------------------------------------
;; The provider interface
;; ---------------------------------------------------------------------------

(deftest clients-answer-the-provider-interface
  (doseq [[provider client] clients]
    (is (= provider (:provider (protocol/capabilities client)))
        "a client reports the provider it belongs to")
    (is (protocol/supports-tools? client))
    (is (protocol/supports-usage? client))
    (is (map? (protocol/chat-request client {:model   "m"
                                             :history [{:role "user"
                                                        :content "hi"}]})))
    (is (map? (protocol/assistant-message client {})))))

(deftest unsupported-features-are-declared-not-faked
  (is (false? (get-in (protocol/capabilities (:ollama clients))
                      [:usage :cost?]))
      "Ollama reports timings, not money")
  (is (true? (get-in (protocol/capabilities (:openrouter clients))
                     [:usage :cost?]))
      "OpenRouter prices every request"))

(deftest tools-are-offered-in-the-providers-dialect
  (let [spec {:function {:name "echo" :parameters {:type "object"}}}
        want [{:type     "function"
               :function {:name "echo" :parameters {:type "object"}}}]]
    (is (= want (protocol/tools (:ollama clients) [spec])))
    (is (= want (protocol/tools (:openrouter clients) [spec])))
    (is (nil? (protocol/tools (:ollama clients) []))
        "no tools means no :tools key, not an empty one")))

(deftest token-usage-is-normalized-per-provider
  (is (= {:input-tokens  10
          :output-tokens 4
          :total-tokens  14
          :cost          nil
          :raw           {:prompt_eval_count 10 :eval_count 4}}
         (protocol/token-usage (:ollama clients)
                               {:prompt_eval_count 10 :eval_count 4})))
  (is (nil? (protocol/token-usage (:ollama clients)
                                  {:message {:role "assistant"}}))
      "Ollama's streamed events carry no counts")
  (is (= {:input-tokens        10
          :output-tokens       4
          :total-tokens        14
          :cached-input-tokens 6
          :reasoning-tokens    2
          :cost                0.25
          :raw                 {:prompt_tokens            10
                                :completion_tokens       4
                                :total_tokens            14
                                :cost                    0.25
                                :prompt_tokens_details   {:cached_tokens 6}
                                :completion_tokens_details {:reasoning_tokens 2}}}
         (protocol/token-usage
          (:openrouter clients)
          {:usage {:prompt_tokens              10
                   :completion_tokens         4
                   :total_tokens              14
                   :cost                      0.25
                   :prompt_tokens_details     {:cached_tokens 6}
                   :completion_tokens_details {:reasoning_tokens 2}}})))
  (is (nil? (protocol/token-usage (:openrouter clients) {}))))

(deftest respond-keeps-the-raw-response-and-the-usage
  (let [response {:message           {:role "assistant" :content "pong"}
                  :prompt_eval_count 3
                  :eval_count        2}]
    (with-redefs [ollama/chat (fn [_ _] response)]
      (is (= {:message  {:role "assistant" :content "pong"}
              :usage    {:input-tokens  3
                         :output-tokens 2
                         :total-tokens  5
                         :cost          nil
                         :raw           {:prompt_eval_count 3 :eval_count 2}}
              :response response}
             (protocol/respond (:ollama clients)
                               {:model   "gemma3"
                                :history [{:role "user" :content "ping"}]}))))))
