(ns clai-plugin-proxmox.ssh-test
  "Tests for the SSH transport of the Proxmox plugin."
  (:require [clai-plugin-proxmox.ssh :as ssh]
            [clai-plugin-proxmox.support :as support]
            [clojure.string :as str]
            [clojure.test :refer :all]))

(deftest quote-arg-leaves-plain-arguments-alone
  (is (= "pvesh" (ssh/quote-arg "pvesh")))
  (is (= "--output-format=json" (ssh/quote-arg :--output-format=json)))
  (is (= "/nodes/pve/qemu/100" (ssh/quote-arg "/nodes/pve/qemu/100"))))

(deftest quote-arg-quotes-what-the-remote-shell-would-split
  (is (= "'two words'" (ssh/quote-arg "two words")))
  (is (= "''" (ssh/quote-arg "")))
  (is (= "'it'\\''s'" (ssh/quote-arg "it's")))
  (is (= "'a;rm -rf b'" (ssh/quote-arg "a;rm -rf b"))))

(deftest target-joins-the-user-and-the-host
  (is (= "root@pve.example.com"
         (ssh/target {:host "pve.example.com" :user "root"})))
  (is (= "pve.example.com" (ssh/target {:host "pve.example.com"})))
  (is (= "root@pve.example.com"
         (ssh/target {:host "root@pve.example.com" :user "root"})))
  (is (= "pve.example.com" (ssh/target {:host "pve.example.com" :user " "}))))

(deftest command-sends-the-non-interactive-defaults
  (is (= ["ssh" "-o" "BatchMode=yes" "-o" "ConnectTimeout=10"
          "root@pve.example.com" "pvesh" "get" "/nodes"]
         (ssh/command {:host "pve.example.com" :user "root"}
                      ["pvesh" "get" "/nodes"]))))

(deftest command-adds-port-identity-and-extra-options
  (is (= ["ssh" "-p" "2222" "-i" "/keys/pve"
          "-o" "BatchMode=yes" "-o" "ConnectTimeout=10"
          "-o" "StrictHostKeyChecking=no"
          "pve" "uptime"]
         (ssh/command {:host        "pve"
                       :port        2222
                       :identity    "/keys/pve"
                       :ssh         "ssh"
                       :ssh-options ["-o" "StrictHostKeyChecking=no"]}
                      "uptime"))))

(deftest command-quotes-every-remote-argument
  (is (= ["ssh" "-o" "BatchMode=yes" "-o" "ConnectTimeout=10" "pve"
          "pvesh" "set" "/nodes/pve/qemu/100/config"
          "--name" "'my vm'"]
         (ssh/command {:host "pve"}
                      ["pvesh" "set" "/nodes/pve/qemu/100/config"
                       "--name" "my vm"]))))

(deftest run-captures-the-remote-output
  (support/with-fake-ssh
    {:out "hello" :err "careful"}
    (fn [server]
      (let [result (ssh/run server ["pvesh" "get" "/version"])]
        (is (true? (:success? result)))
        (is (= "hello" (str/trim (:out result))))
        (is (= "careful" (str/trim (:err result))))
        (is (= 0 (:exit result)))
        (is (= ["-o" "BatchMode=yes" "-o" "ConnectTimeout=10"
                "root@pve.example.com" "pvesh" "get" "/version"]
               (support/logged-args)))))))

(deftest run-returns-the-failure-instead-of-throwing
  (support/with-fake-ssh
    {:err "permission denied" :exit 255}
    (fn [server]
      (let [result (ssh/run server ["pvesh" "get" "/nodes"])]
        (is (false? (:success? result)))
        (is (= 255 (:exit result)))
        (is (= "permission denied" (str/trim (:err result))))))))

(deftest check!-throws-with-the-remote-output
  (support/with-fake-ssh
    {:err "permission denied" :exit 255}
    (fn [server]
      (let [error (try
                    (ssh/check! (ssh/run server ["pvesh" "get" "/nodes"])
                                {:label "pvesh" :data-prefix "pve"})
                    (catch clojure.lang.ExceptionInfo e e))]
        (is (instance? clojure.lang.ExceptionInfo error))
        (is (str/starts-with? (ex-message error) "pvesh command failed (exit 255)"))
        (is (str/includes? (ex-message error) "permission denied"))
        (is (= 255 (:pve/exit (ex-data error))))))))
