(ns clai-plugin-proxmox.plugin-test
  "Tests for the Proxmox plugin descriptor and its hooks."
  (:require [clai-plugin-proxmox.plugin :as plugin]
            [clai-plugin-proxmox.pve :as pve]
            [clojure.string :as str]
            [clojure.test :refer :all]))

(def ^:private server
  "The plugin configuration the tests load the plugin with."
  {:host "pve.example.com" :user "root" :port 2222})

(defn- with-session-namespace
  "Call `f` with a fresh namespace named `sym`, removing it afterwards."
  [sym f]
  (let [ns (create-ns sym)]
    (try
      (f ns)
      (finally
        (remove-ns sym)))))

(deftest server-config-requires-a-host
  (is (= server (plugin/server-config server)))
  (let [error (try (plugin/server-config {:user "root"})
                   (catch clojure.lang.ExceptionInfo e e))]
    (is (instance? clojure.lang.ExceptionInfo error))
    (is (str/includes? (ex-message error) ":host"))))

(deftest seed-namespace!-adds-the-shims
  (with-session-namespace
    'clai-plugin-proxmox.plugin-test-session
    (fn [ns]
      (is (identical? ns (plugin/seed-namespace! ns server)))
      (is (= 'clai-plugin-proxmox.pve
             (ns-name (get (ns-aliases ns) 'pve))))
      (is (= server
             (var-get (get (ns-interns ns) pve/server-var-name))))
      (is (true? (:dynamic (meta (get (ns-interns ns) pve/server-var-name)))))
      (is (= server (binding [*ns* ns] (pve/server)))))))

(deftest seed-namespace!-replaces-the-previous-configuration
  (with-session-namespace
    'clai-plugin-proxmox.plugin-test-reseed
    (fn [ns]
      (plugin/seed-namespace! ns server)
      (plugin/seed-namespace! ns {:host "other.example.com"})
      (is (= {:host "other.example.com"}
             (var-get (get (ns-interns ns) pve/server-var-name)))))))

(deftest prompt-note-describes-the-server-and-the-shims
  (let [note (plugin/prompt-note server)]
    (is (str/includes? note "root@pve.example.com"))
    (is (str/includes? note "(pve/nodes)"))
    (is (str/includes? note "(pve/wait-for-task upid)"))))

(deftest plugin-hook-seeds-the-namespace-it-builds
  (with-session-namespace
    'clai-plugin-proxmox.plugin-test-built
    (fn [ns]
      (let [hook   (get-in (plugin/plugin server) [:hooks :namespace-builder])
            built  (hook {:opts {} :plugin {:name "proxmox"}}
                         (fn [_ctx] ns))]
        (is (identical? ns built))
        (is (contains? (ns-aliases ns) 'pve))))))

(deftest plugin-hook-appends-the-note-to-the-system-prompt
  (let [hook   (get-in (plugin/plugin server) [:hooks :system-prompt])
        prompt (hook {:plugin {:name "proxmox"}} (fn [_ctx] "Base prompt."))]
    (is (str/starts-with? prompt "Base prompt.\n\n## Proxmox VE"))
    (is (str/ends-with? prompt "away."))))

(deftest plugin-hook-is-the-whole-prompt-without-one
  (let [hook   (get-in (plugin/plugin server) [:hooks :system-prompt])
        prompt (hook {} (fn [_ctx] nil))]
    (is (str/starts-with? prompt "## Proxmox VE"))))

(deftest plugin-descriptor-documents-itself
  (let [descriptor (plugin/plugin server)]
    (is (str/includes? (:description descriptor) "Proxmox"))
    (is (= "1.0.0" (:version descriptor)))
    (is (= #{:namespace-builder :system-prompt}
           (set (keys (:hooks descriptor)))))))
