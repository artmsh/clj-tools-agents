(ns tools.agents.token-test
  "tools.agents.token/token-cache: expiry, skew, single-flight, failure
   propagation and recovery, invalidation. A fake clock drives expiry; the
   concurrency tests block fetch! on a latch so every caller is waiting on
   the same in-flight fetch."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.token :as token]))

(defn- counting-fetch
  "fetch! returning \"t1\", \"t2\", ... with expires-at (f n) and a call counter."
  [calls expires-at-fn]
  (fn []
    (let [n (swap! calls inc)]
      {:token (str "t" n) :expires-at (expires-at-fn n)})))

(deftest token-source-predicate
  (is (token/token-source? (token/token-cache {:fetch! (fn [] {:token "x"})})))
  (is (not (token/token-source? "static-key")))
  (is (not (token/token-source? {:token "x"}))))

(deftest caches-until-refresh-point
  (let [now   (atom 0)
        calls (atom 0)
        c     (token/token-cache {:fetch! (counting-fetch calls (fn [_] (+ @now 100000)))
                                  :refresh-skew-ms 10000
                                  :now-ms #(deref now)})]
    (is (= "t1" (token/token! c)))
    (is (= "t1" (token/token! c)))
    (is (= 1 @calls) "no fetch at construction, one on first use, none while fresh")
    (testing "still cached just before expires-at - skew"
      (reset! now 89999)
      (is (= "t1" (token/token! c)))
      (is (= 1 @calls)))
    (testing "refreshed inside the skew window, before expiry"
      (reset! now 90000)
      (is (= "t2" (token/token! c)))
      (is (= 2 @calls)))))

(deftest refreshes-after-expiry-with-zero-skew
  (let [now   (atom 0)
        calls (atom 0)
        c     (token/token-cache {:fetch! (counting-fetch calls (fn [_] (+ @now 1000)))
                                  :refresh-skew-ms 0
                                  :now-ms #(deref now)})]
    (is (= "t1" (token/token! c)))
    (reset! now 999)
    (is (= "t1" (token/token! c)))
    (reset! now 1000)
    (is (= "t2" (token/token! c)))
    (is (= 2 @calls))))

(deftest skew-capped-at-half-the-lifetime
  (let [now   (atom 0)
        calls (atom 0)
        ;; 10 s token, 60 s skew: without the cap it would refetch every call.
        c     (token/token-cache {:fetch! (counting-fetch calls (fn [_] (+ @now 10000)))
                                  :refresh-skew-ms 60000
                                  :now-ms #(deref now)})]
    (is (= "t1" (token/token! c)))
    (reset! now 4999)
    (is (= "t1" (token/token! c)))
    (reset! now 5000)
    (is (= "t2" (token/token! c)))))

(deftest nil-expiry-caches-until-invalidated
  (let [now   (atom 0)
        calls (atom 0)
        c     (token/token-cache {:fetch! (counting-fetch calls (constantly nil)) :now-ms #(deref now)})]
    (is (= "t1" (token/token! c)))
    (reset! now Long/MAX_VALUE)
    (is (= "t1" (token/token! c)))
    (is (true? (token/invalidate! c)))
    (is (= "t2" (token/token! c)))
    (is (= 2 @calls))))

(deftest invalidate-compare-and-clear
  (let [calls (atom 0)
        c     (token/token-cache {:fetch! (counting-fetch calls (constantly nil))})]
    (is (= "t1" (token/token! c)))
    (testing "a stale used token does not clear a newer cached one"
      (is (true? (token/invalidate! c "t1")))
      (is (= "t2" (token/token! c)))
      (is (true? (token/invalidate! c "t1")) "still true: a retry gets the newer token")
      (is (= "t2" (token/token! c)))
      (is (= 2 @calls)))
    (testing "the matching used token clears"
      (token/invalidate! c "t2")
      (is (= "t3" (token/token! c))))))

(deftest single-flight-under-concurrency
  (let [n       16
        calls   (atom 0)
        release (promise)
        c       (token/token-cache {:fetch! (fn []
                                              (swap! calls inc)
                                              @release
                                              {:token "shared" :expires-at nil})})
        futs    (doall (repeatedly n #(future (token/token! c))))]
    ;; Let every future reach token! and block on the one in-flight fetch.
    (Thread/sleep 200)
    (deliver release true)
    (is (= (repeat n "shared") (map #(deref % 5000 :timeout) futs)))
    (is (= 1 @calls))))

(deftest failed-refresh-propagates-to-all-waiters-then-recovers
  (let [n        8
        calls    (atom 0)
        release  (promise)
        fail?    (atom true)
        c        (token/token-cache {:fetch! (fn []
                                               (swap! calls inc)
                                               @release
                                               (if @fail?
                                                 (throw (ex-info "exchange failed" {:type ::boom}))
                                                 {:token "ok" :expires-at nil}))})
        futs     (doall (repeatedly n #(future (try (token/token! c)
                                                    (catch Exception e (:type (ex-data e)))))))]
    (Thread/sleep 200)
    (deliver release true)
    (is (= (repeat n ::boom) (map #(deref % 5000 :timeout) futs)))
    (is (= 1 @calls) "one failed fetch shared by every waiter")
    (testing "the failure does not poison later calls"
      (reset! fail? false)
      (is (= "ok" (token/token! c)))
      (is (= 2 @calls)))))

(deftest failed-fetch-single-caller-rethrows-original
  (let [c (token/token-cache {:fetch! (fn [] (throw (java.io.IOException. "down")))})]
    (is (thrown-with-msg? java.io.IOException #"down" (token/token! c)))
    (is (thrown-with-msg? java.io.IOException #"down" (token/token! c)))))

(deftest malformed-fetch-result-is-typed-and-redacted
  (doseq [bad [nil "tok" {:token ""} {:token 42} {:token "secret-tok" :expires-at "soon"}]]
    (let [c (token/token-cache {:fetch! (constantly bad)})
          e (try (token/token! c) nil (catch Exception e e))]
      (is (= :tools.agents.token/invalid-fetch-result (:type (ex-data e))) (pr-str bad))
      (is (not (re-find #"secret-tok" (str (ex-message e) (pr-str (ex-data e)))))))))

(deftest options-validated
  (is (= :tools.agents.token/invalid-options
         (:type (ex-data (try (token/token-cache {}) (catch Exception e e))))))
  (is (= :tools.agents.token/invalid-options
         (:type (ex-data (try (token/token-cache {:fetch! (fn []) :refresh-skew-ms -1})
                              (catch Exception e e)))))))

(deftest a-waiter-does-not-see-the-interruption-of-the-fetcher
  ;; as it is, and as a fetch! that sends a request may wrap it
  (doseq [wrap [identity #(ex-info "token exchange failed" {:type ::exchange} (java.io.IOException. ^Throwable %))]]
    (let [calls    (atom 0)
          fetching (promise)
          c        (token/token-cache
                    {:fetch! (fn []
                               (if (= 1 (swap! calls inc))
                                 (do (deliver fetching true)
                                     (try (Thread/sleep 60000) (catch InterruptedException e (throw (wrap e)))))
                                 {:token "ok" :expires-at nil}))})
          got      (promise)
          fetcher  (Thread. (fn [] (deliver got (try (token/token! c) (catch Throwable e e)))))]
      (.start fetcher)
      (is (true? (deref fetching 10000 :timeout)))
      (let [waiters (doall (repeatedly 4 #(future (try (token/token! c) (catch Throwable e e)))))]
        (Thread/sleep 200)
        (.interrupt fetcher)
        (is (instance? Throwable (deref got 10000 :timeout)) "the fetcher itself is interrupted")
        (is (= (repeat 4 "ok") (map #(deref % 10000 :timeout) waiters)))
        (is (= 2 @calls) "one of the waiters fetches, for all of them")))))

(deftest a-fetch-that-asks-its-own-source-is-refused
  (let [source (promise)
        calls  (atom 0)
        c      (token/token-cache {:fetch! (fn []
                                             (if (= 1 (swap! calls inc))
                                               {:token (token/token! @source) :expires-at nil}
                                               {:token "ok" :expires-at nil}))})
        _      (deliver source c)
        result (promise)
        t      (Thread. (fn [] (deliver result (try (token/token! c) (catch Throwable e e)))))]
    (.start t)
    (is (= :tools.agents.token/recursive-fetch (:type (ex-data (deref result 3000 :timeout)))))
    (.interrupt t)
    (.join t 10000)
    (is (= "ok" (token/token! c)) "the next call fetches again")))

(deftest a-clock-behind-the-time-of-the-fetch-makes-the-token-stale
  (let [now   (atom 1000000)
        calls (atom 0)
        c     (token/token-cache {:fetch! (counting-fetch calls (fn [_] (+ @now 100000))) :now-ms #(deref now)})]
    (is (= "t1" (token/token! c)))
    (reset! now 999999)
    (is (= "t2" (token/token! c)) "how much of its life is left cannot be known")
    (is (= "t2" (token/token! c)) "fetched at the new time, so fresh")
    (reset! now 1000000)
    (is (= "t2" (token/token! c)))
    (is (= 2 @calls)))
  (testing "a token that never expires does not depend on the clock"
    (let [now (atom 1000) calls (atom 0)
          c   (token/token-cache {:fetch! (counting-fetch calls (constantly nil)) :now-ms #(deref now)})]
      (token/token! c)
      (reset! now 0)
      (is (= "t1" (token/token! c))))))

(deftest a-token-already-expired-when-fetched-is-returned-once
  (let [calls (atom 0)
        c     (token/token-cache {:fetch! (counting-fetch calls (constantly 999)) :now-ms (constantly 1000)})]
    (is (= ["t1" "t2" "t3"] (repeatedly 3 #(token/token! c))))))

(deftest invalidate-during-a-fetch-leaves-its-waiters-alone
  (let [calls (atom 0) started (promise) release (promise)
        c     (token/token-cache {:fetch! (fn []
                                            (let [n (swap! calls inc)]
                                              (when (= n 1) (deliver started true) (deref release 10000 nil))
                                              {:token (str "t" n) :expires-at nil}))})
        futs  (doall (repeatedly 8 #(future (token/token! c))))]
    (is (true? (deref started 10000 :timeout)))
    (Thread/sleep 100) ; lets the others reach the wait; passes without it too
    (token/invalidate! c "t0")
    (deliver release true)
    (is (= (repeat 8 "t1") (map #(deref % 10000 :timeout) futs)))
    (is (= 1 @calls))))

(deftest a-token-no-header-can-carry-is-not-kept
  (doseq [bad ["bad\n" (str "bad" (char 0)) (str "bad" (char 0x4e2d)) (str "bad" (char 0xe9)) "  "]]
    (testing (pr-str bad)
      (let [calls (atom 0) started (promise) release (promise)
            c     (token/token-cache {:fetch! (fn []
                                                (if (= 1 (swap! calls inc))
                                                  (do (deliver started true) (deref release 10000 nil) {:token bad :expires-at nil})
                                                  {:token "good" :expires-at nil}))})
            first-caller (future (token/token! c))]
        (is (true? (deref started 10000 :timeout)))
        (let [waiter (future (token/token! c))]
          (Thread/sleep 50) ; a waiter that comes too late gets "good"
          (deliver release true)
          (is (= bad (deref first-caller 10000 :timeout)) "its client refuses it")
          (is (contains? #{bad "good"} (deref waiter 10000 :timeout))))
        (is (= ["good" "good"] [(token/token! c) (token/token! c)]))
        (is (= 2 @calls))))))
