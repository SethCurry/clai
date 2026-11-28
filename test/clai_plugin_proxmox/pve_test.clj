(ns clai-plugin-proxmox.pve-test
  "Tests for the `pvesh` shims of the Proxmox plugin."
  (:require [clai-plugin-proxmox.pve :as pve]
            [clai-plugin-proxmox.support :as support]
            [clojure.string :as str]
            [clojure.test :refer :all]))

;; ---------------------------------------------------------------------------
;; Command construction
;; ---------------------------------------------------------------------------

(deftest path-joins-segments
  (is (= "/nodes/pve/qemu/100/status"
         (pve/path :nodes "pve" :qemu 100 :status)))
  (is (= "/nodes/pve" (pve/path "/nodes" "pve")))
  (is (= "/nodes/pve" (pve/path ["/nodes" "pve"])))
  (is (= "/nodes/pve" (pve/path :nodes nil "pve" "")))
  (is (= "/" (pve/path))))

(deftest param-args-renders-options
  (is (= [] (pve/param-args nil)))
  (is (= ["--memory" "2048" "--onboot" "1" "--startup" "0"]
         (pve/param-args {:memory 2048 :startup false :onboot true})))
  (is (= ["--net0" "a" "--net0" "b" "--note" "x"]
         (pve/param-args {:note "x" :net0 ["a" "b"]})))
  (is (= [] (pve/param-args {:unset nil}))))

(deftest kind-segment-names-the-guest-kind
  (is (= "qemu" (pve/kind-segment :vm)))
  (is (= "qemu" (pve/kind-segment "qemu")))
  (is (= "lxc" (pve/kind-segment :ct)))
  (is (= "lxc" (pve/kind-segment "lxc"))))

(deftest guest-path-addresses-a-vm-or-a-container
  (is (= "/nodes/pve/qemu/100" (pve/guest-path :vm "pve" 100)))
  (is (= "/nodes/pve/lxc/101/status" (pve/guest-path :ct "pve" 101 :status)))
  (is (= "/nodes/pve/qemu/100/snapshot/before"
         (pve/guest-path :vm "pve" 100 :snapshot "before"))))

(deftest command-requests-json
  (is (= ["pvesh" "get" "/cluster/resources" "--output-format" "json"]
         (pve/command {:host "pve"} :get "/cluster/resources" nil)))
  (is (= ["/usr/bin/pvesh" "create" "/nodes/pve/qemu/100/status/start"
          "--output-format" "json"]
         (pve/command {:host "pve" :pvesh "/usr/bin/pvesh"}
                      "create" (pve/guest-path :vm "pve" 100 :status "start")
                      {})))
  (is (= ["pvesh" "get" "/nodes" "--output-format" "yaml"]
         (pve/command {:host "pve"} :get :nodes {:output-format "yaml"}))))

;; ---------------------------------------------------------------------------
;; Server resolution
;; ---------------------------------------------------------------------------

(deftest configured-server-prefers-the-calling-namespace
  (let [ns-sym 'clai-plugin-proxmox.pve-test-session
        ns     (create-ns ns-sym)]
    (try
      (intern ns pve/server-var-name {:host "session.example.com"})
      (is (= {:host "session.example.com"}
             (binding [*ns* ns] (pve/configured-server))))
      (is (= {:host "session.example.com"}
             (binding [*ns* ns] (pve/server))))
      (is (= {:host "explicit.example.com"}
             (binding [*ns* ns]
               (pve/server {:server {:host "explicit.example.com"}}))))
      (finally
        (remove-ns ns-sym)))))

(deftest configured-server-falls-back-to-the-bound-var
  (is (= {:host "bound.example.com"}
         (binding [pve/*server* {:host "bound.example.com"}]
           (pve/configured-server)))))

(deftest configured-server-explains-how-to-configure-it
  (let [error (try (pve/configured-server)
                   (catch clojure.lang.ExceptionInfo e e))]
    (is (instance? clojure.lang.ExceptionInfo error))
    (is (str/includes? (ex-message error) "*pve-server*"))))

;; ---------------------------------------------------------------------------
;; Calls
;; ---------------------------------------------------------------------------

(deftest call-parses-the-json-response
  (support/with-fake-ssh
    {:out "[{\"node\":\"pve\",\"status\":\"online\"}]"}
    (fn [server]
      (let [result (pve/call :get :nodes {:server server})]
        (is (true? (:success? result)))
        (is (= [{:node "pve" :status "online"}] (:value result)))
        (is (= ["-o" "BatchMode=yes" "-o" "ConnectTimeout=10"
                "root@pve.example.com" "pvesh" "get" "/nodes"
                "--output-format" "json"]
               (support/logged-args)))))))

(deftest call-keeps-a-failure-in-the-result
  (support/with-fake-ssh
    {:err "no such node" :exit 2}
    (fn [server]
      (let [result (pve/call :get (pve/path :nodes "nope" :status)
                             {:server server})]
        (is (false? (:success? result)))
        (is (nil? (:value result)))
        (is (str/includes? (:err result) "no such node"))))))

(deftest call!-throws-with-the-failure
  (support/with-fake-ssh
    {:err "no such node" :exit 2}
    (fn [server]
      (let [error (try
                    (pve/call! :get (pve/path :nodes "nope" :status)
                               {:server server})
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (instance? clojure.lang.ExceptionInfo error))
        (is (str/includes? (ex-message error) "no such node"))
        (is (= 2 (:pve/exit (ex-data error))))))))

(deftest call-passes-params-as-options
  (support/with-fake-ssh
    {:out "[{\"id\":\"qemu/100\"}]"}
    (fn [server]
      (is (= [{:id "qemu/100"}]
             (pve/resources {:type "qemu" :server server})))
      (is (= ["-o" "BatchMode=yes" "-o" "ConnectTimeout=10"
              "root@pve.example.com" "pvesh" "get" "/cluster/resources"
              "--output-format" "json" "--type" "qemu"]
             (support/logged-args))))))

;; ---------------------------------------------------------------------------
;; Cluster and guest queries
;; ---------------------------------------------------------------------------

(deftest resources-list-the-cluster
  (support/with-fake-ssh
    {:out (str "[{\"id\":\"qemu/100\",\"type\":\"qemu\",\"node\":\"pve\","
               "\"vmid\":100,\"status\":\"running\"},"
               "{\"id\":\"lxc/101\",\"type\":\"lxc\",\"node\":\"pve\","
               "\"vmid\":101,\"status\":\"stopped\"},"
               "{\"id\":\"node/pve\",\"type\":\"node\",\"node\":\"pve\"}]")}
    (fn [server]
      (is (= [100 101] (map :vmid (pve/guests {:server server}))))
      (is (= [100] (map :vmid (pve/vms {:server server}))))
      (is (= ["lxc/101"] (map :id (pve/containers {:server server})))))))

(deftest guest-queries-address-the-node-and-the-vmid
  (support/with-fake-ssh
    {:out "{\"status\":\"running\",\"name\":\"web\"}"}
    (fn [server]
      (is (= {:status "running" :name "web"}
             (pve/guest-status "pve" 100 {:server server})))
      (is (= ["-o" "BatchMode=yes" "-o" "ConnectTimeout=10"
              "root@pve.example.com" "pvesh" "get"
              "/nodes/pve/qemu/100/status" "--output-format" "json"]
             (support/logged-args))))))

(deftest guest-queries-address-containers-with-kind
  (support/with-fake-ssh
    {:out "{\"status\":\"stopped\"}"}
    (fn [server]
      (is (= {:status "stopped"}
             (pve/guest-status "pve" 101 {:kind :ct :server server})))
      (is (str/includes? (str/join " " (support/logged-args))
                         "/nodes/pve/lxc/101/status")))))

(deftest guest-actions-return-the-task-upid
  (support/with-fake-ssh
    {:out "\"UPID:pve:0001D2E4:0001D2E4:5F0B5E8A:qmstart:100:root@pam:\""}
    (fn [server]
      (is (= "UPID:pve:0001D2E4:0001D2E4:5F0B5E8A:qmstart:100:root@pam:"
             (pve/start-guest "pve" 100 {:server server})))
      (is (= ["-o" "BatchMode=yes" "-o" "ConnectTimeout=10"
              "root@pve.example.com" "pvesh" "create"
              "/nodes/pve/qemu/100/status/start" "--output-format" "json"]
             (support/logged-args))))))

(deftest snapshots-carry-the-snapshot-name-quoted
  (support/with-fake-ssh
    {:out "\"UPID:pve:0002:0002:5F0B5E8A:qmsnapshot:100:root@pam:\""}
    (fn [server]
      (is (str/starts-with?
           (pve/create-snapshot "pve" 100 "before upgrade" {:server server})
           "UPID:pve:"))
      (is (= ["-o" "BatchMode=yes" "-o" "ConnectTimeout=10"
              "root@pve.example.com" "pvesh" "create"
              "/nodes/pve/qemu/100/snapshot" "--output-format" "json"
              "--snapname" "'before upgrade'"]
             (support/logged-args))))))

;; ---------------------------------------------------------------------------
;; Tasks
;; ---------------------------------------------------------------------------

(deftest parse-upid-splits-a-task-id
  (is (= {:node      "pve"
          :pid       "0001D2E4"
          :pstart    "0001D2E4"
          :starttime "5F0B5E8A"
          :type      "qmstart"
          :id        "100"
          :user      "root@pam"}
         (pve/parse-upid "UPID:pve:0001D2E4:0001D2E4:5F0B5E8A:qmstart:100:root@pam:")))
  (is (nil? (pve/parse-upid "not a upid")))
  (is (nil? (pve/parse-upid nil))))

(deftest wait-for-task-returns-the-finished-task
  (support/with-fake-ssh
    {:out "{\"status\":\"stopped\",\"exitstatus\":\"OK\"}"}
    (fn [server]
      (is (= {:status "stopped" :exitstatus "OK"}
             (pve/wait-for-task
              "UPID:pve:0001D2E4:0001D2E4:5F0B5E8A:qmstart:100:root@pam:"
              {:server server})))
      (is (str/includes? (str/join " " (support/logged-args))
                         "/nodes/pve/tasks/UPID:pve:0001D2E4")))))

(deftest wait-for-task-gives-up-on-a-stuck-task
  (support/with-fake-ssh
    {:out "{\"status\":\"running\"}"}
    (fn [server]
      (let [error (try
                    (pve/wait-for-task "UPID:pve:1:2:3:qmstart:100:root@pam:"
                                       {:server server :timeout 0 :interval 0})
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (instance? clojure.lang.ExceptionInfo error))
        (is (str/includes? (ex-message error) "still running"))))))

(deftest wait-for-task-needs-a-task-id
  (let [error (try (pve/wait-for-task "nonsense")
                   (catch clojure.lang.ExceptionInfo e e))]
    (is (instance? clojure.lang.ExceptionInfo error))
    (is (str/includes? (ex-message error) "Not a Proxmox task UPID"))))
