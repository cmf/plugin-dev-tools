(ns plugin-dev-tools.build-test
  (:require [babashka.fs :as fs]
            [clojure.data.json :as json]
            [clojure.test :refer :all]
            [plugin-dev-tools.build :as build]))

(defn- run-package
  [args]
  (let [compile-calls (atom 0)
        deleted-paths (atom [])
        slurp* clojure.core/slurp
        result (atom {})]
    (with-redefs [build/module-info (fn [_]
                                      [{:module "main"
                                        :module-path "."
                                        :main-plugin? true
                                        :plugin-directory "main-plugin"
                                        :ksp {:processor-module "processor"}
                                        :ksp-test {:processor-module "processor"}}])
                  clojure.tools.build.api/delete (fn [{:keys [path]}]
                                                   (swap! deleted-paths conj path))
                  build/compile-module (fn [_] (swap! compile-calls inc))
                  build/sync-kotlinc-plugin (fn [] nil)
                  build/prepare-sandbox (fn [_] nil)
                  build/package-plugin (fn [_] nil)
                  clojure.core/slurp (fn [path]
                                       (if (= path "plugin.edn")
                                         "{:base-version \"1.0.0\" :platform-version \"261\"}"
                                         (slurp* path)))]
      (build/package args)
      (reset! result {:compile @compile-calls
                      :deleted @deleted-paths}))
    @result))

(deftest test-kotlinc-lib-paths-puts-serialization-core-first
  (is (= ["/sdk/lib/intellij.libraries.kotlinx.serialization.core.jar"
          "/m2/kotlinx-serialization-core-jvm-1.9.0.jar"
          "/sdk/lib/intellij.libraries.ktor.utils.jar"
          "/sdk/lib/intellij.libraries.kotlinx.serialization.json.jar"
          "/m2/clojure-1.12.0.jar"]
         (#'build/kotlinc-lib-paths ["/sdk/lib/intellij.libraries.ktor.utils.jar"
                                     "/sdk/lib/intellij.libraries.kotlinx.serialization.core.jar"
                                     "/sdk/lib/intellij.libraries.kotlinx.serialization.json.jar"
                                     "/m2/clojure-1.12.0.jar"
                                     "/m2/kotlinx-serialization-core-jvm-1.9.0.jar"]))))

(deftest test-kotlinc-jvm-default-opt-uses-legacy-flag-before-kotlin-2-2
  (is (= "-Xjvm-default=all"
         (#'build/kotlinc-jvm-default-opt "2.1.21")))
  (is (= "-Xjvm-default=all"
         (#'build/kotlinc-jvm-default-opt "1.9.25"))))

(deftest test-kotlinc-jvm-default-opt-uses-no-compatibility-on-kotlin-2-2-and-newer
  (is (= "-jvm-default=no-compatibility"
         (#'build/kotlinc-jvm-default-opt "2.2.0")))
  (is (= "-jvm-default=no-compatibility"
         (#'build/kotlinc-jvm-default-opt "2.2.10")))
  (is (= "-jvm-default=no-compatibility"
         (#'build/kotlinc-jvm-default-opt "2.3.0-Beta1"))))

(deftest test-module-info-uses-sdk-min-required-java-version-as-jvm-target
  (let [sdk-dir (fs/create-temp-dir {:prefix "sdk-"})
        product-info (fs/path sdk-dir "product-info.json")
        slurp* clojure.core/slurp]
    (try
      (spit (str product-info) (json/write-str {:minRequiredJavaVersion 25}))
      (with-redefs [clojure.core/slurp (fn [path]
                                         (case (str path)
                                           "plugin.edn" "{:kotlin-version \"2.3.10\" :modules {\"main\" {:description \"Main\"}}}"
                                           "deps.edn" (pr-str {:aliases {:sdk {:extra-deps {'intellij/sdk {:local/root (str sdk-dir)}}}}})
                                           (slurp* path)))]
        (is (= "25" (:jvm-target (first (build/module-info {}))))))
      (finally
        (fs/delete-tree sdk-dir)))))

(deftest test-ksp-options-use-module-jvm-target
  (let [opts (#'build/module-ksp-options {:module "main"
                                          :module-path "."
                                          :jvm-target "25"
                                          :ksp {:processor-module "processor"}
                                          :all-modules {"processor" {:module-path "processor"
                                                                     :jar-file "processor/build/distributions/processor.jar"}}}
                                         false)]
    (is (= "25" (:jvm-target opts)))))

(deftest test-ksp-test-options-use-test-source-roots-and-production-libraries
  (let [opts (#'build/module-ksp-options {:module "main"
                                          :module-path "."
                                          :depends ["dep"]
                                          :jvm-target "25"
                                          :kotlin-test-paths ["test/java" "test/kotlin" "test/generated"]
                                          :java-test-paths ["test/java" "test/generated"]
                                          :ksp-test {:processor-module "processor"}
                                          :all-modules {"processor" {:module-path "processor"
                                                                     :jar-file "processor/build/distributions/processor.jar"}}}
                                         true)]
    (is (= ["test/java" "test/kotlin"] (:src-dirs opts)))
    (is (= ["out/production/main" "out/production/dep"] (:extra-libraries opts)))))

(deftest test-ksp-run-uses-explicit-source-roots-and-appends-extra-libraries
  (let [src-dir (fs/create-temp-dir {:prefix "ksp-src-"})
        fallback-src-dir (fs/create-temp-dir {:prefix "ksp-fallback-src-"})
        captured (atom nil)]
    (try
      (with-redefs [clojure.tools.build.api/create-basis (fn [{:keys [aliases]}]
                                                           (if (some #{:ksp-plugin} aliases)
                                                             {:libs {'tool {:paths ["ksp-tool.jar"]}}
                                                              :classpath-roots []}
                                                             {:libs {'lib {:paths ["library.jar"]}}
                                                              :classpath-roots [(str fallback-src-dir)]}))
                    clojure.tools.build.tasks.process/process (fn [args]
                                                                (reset! captured args))]
        (build/ksp-run {:processor-jar "processor.jar"
                        :output-dir "generated/ksp"
                        :src-dirs [(str src-dir)]
                        :extra-libraries ["out/production/main"]
                        :ksp-main nil})
        (let [command-args (:command-args @captured)
              arg-after (fn [arg]
                          (second (drop-while #(not= arg %) command-args)))]
          (is (= (str src-dir) (arg-after "-source-roots")))
          (is (not (re-find (re-pattern (java.util.regex.Pattern/quote (str fallback-src-dir)))
                            (arg-after "-source-roots"))))
          (is (= (str "library.jar" java.io.File/pathSeparator "out/production/main")
                 (arg-after "-libraries")))))
      (finally
        (fs/delete-tree src-dir)
        (fs/delete-tree fallback-src-dir)))))

(deftest test-generate-ksp-compiles-production-before-test-ksp
  (let [calls (atom [])
        processor {:module "processor"}
        main {:module "main"
              :ksp {:processor-module "processor"}
              :ksp-test {:processor-module "processor"}}
        modules [(assoc processor :all-modules {"processor" processor "main" main})
                 (assoc main :all-modules {"processor" processor "main" main})]]
    (with-redefs [build/module-info (fn [_] modules)
                  build/compile-module (fn [module]
                                         (swap! calls conj [:compile (:module module)]))
                  build/build-module (fn [module]
                                       (swap! calls conj [:build (:module module)]))
                  build/run-module-ksp (fn [module test?]
                                         (swap! calls conj [:ksp (:module module) test?]))]
      (build/generate-ksp {})
      (is (= [[:compile "processor"]
              [:build "processor"]
              [:compile "main"]
              [:ksp "main" true]]
             @calls)))))

(deftest test-package-compiles-by-default-and-cleans-only-production
  (let [{:keys [compile deleted]} (run-package {})]
    (is (= 1 compile))
    (is (some #{"out/production"} deleted))
    (is (some #{"src/generated/ksp"} deleted))
    (is (not (some #{"out/test"} deleted)))
    (is (not (some #{"test/generated/ksp"} deleted)))))

(deftest test-package-skips-compile-and-clean-when-disabled
  (let [{:keys [compile deleted]} (run-package {:compile false})]
    (is (= 0 compile))
    (is (empty? deleted))))

(deftest test-clean-cleans-production-and-test-outputs
  (let [deleted-paths (atom [])]
    (with-redefs [build/module-info (fn [_]
                                      [{:module "main"
                                        :module-path "."
                                        :main-plugin? true
                                        :plugin-directory "main-plugin"
                                        :ksp {:processor-module "processor"}
                                        :ksp-test {:processor-module "processor"}}])
                  clojure.tools.build.api/delete (fn [{:keys [path]}]
                                                   (swap! deleted-paths conj path))]
      (build/clean {})
      (is (some #{"out/production"} @deleted-paths))
      (is (some #{"src/generated/ksp"} @deleted-paths))
      (is (some #{"out/test"} @deleted-paths))
      (is (some #{"test/generated/ksp"} @deleted-paths)))))

(deftest test-clean-sandbox-deletes-entire-sandbox-root
  (let [delete-calls (atom [])
        clean-sandbox-var (ns-resolve 'plugin-dev-tools.build 'clean-sandbox)]
    (is (some? clean-sandbox-var))
    (when clean-sandbox-var
      (with-redefs [clojure.tools.build.api/delete (fn [args]
                                                     (swap! delete-calls conj args))]
        (clean-sandbox-var {:sandbox-dir "/tmp/sandbox"}))
      (is (= [{:path "/tmp/sandbox"}] @delete-calls)))))

(deftest test-debug-enabled?
  (is (true? (#'build/debug-enabled? {:debug true})))
  (is (true? (#'build/debug-enabled? {:debug "true"})))
  (is (true? (#'build/debug-enabled? {:debug "yes"})))
  (is (false? (#'build/debug-enabled? {})))
  (is (false? (#'build/debug-enabled? {:debug false})))
  (is (false? (#'build/debug-enabled? {:debug "no"}))))

(deftest test-resolve-debug-port
  (with-redefs [build/find-free-port (fn [] 43123)]
    (is (nil? (#'build/resolve-debug-port {:debug false})))
    (is (= 43123 (#'build/resolve-debug-port {:debug true})))
    (is (= 5005 (#'build/resolve-debug-port {:debug true :debug-port 5005})))
    (is (= 5006 (#'build/resolve-debug-port {:debug true :debug-port "5006"})))
    (is (= 5007 (#'build/resolve-debug-port {:debug true :port 5007})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Invalid :debug-port/:port"
                          (#'build/resolve-debug-port {:debug true :debug-port "abc"})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Invalid :debug-port/:port"
                          (#'build/resolve-debug-port {:debug true :debug-port 70000})))))

(deftest test-ide-params-preserves-existing-sandbox-state-and-prints-launch-json
  (let [compile-calls (atom 0)
        prepared (atom nil)
        sdk-dir (fs/create-temp-dir {:prefix "sdk-"})
        sandbox-dir (fs/create-temp-dir {:prefix "sandbox-"})
        marker-file (fs/path sandbox-dir "config" "recentProjects.xml")
        a-jar (fs/path sdk-dir "lib" "a.jar")
        b-jar (fs/path sdk-dir "lib" "b.jar")
        expected-sandbox (str (fs/absolutize sandbox-dir))]
    (try
      (fs/create-dirs (fs/parent marker-file))
      (spit (str marker-file) "<recentProjects />")
      (fs/create-dirs (fs/parent a-jar))
      (spit (str a-jar) "")
      (spit (str b-jar) "")
      (let [stdout (with-out-str
                     (with-redefs [build/module-info (fn [_] [{:module "main"}])
                                   build/compile-module (fn [_] (swap! compile-calls inc))
                                   build/prepare-sandbox (fn [args] (reset! prepared args))
                                   plugin-dev-tools.testing/find-intellij-sdk (fn [] (str sdk-dir))
                                   build/get-plugin-id (fn [] "com.example.plugin")
                                   plugin-dev-tools.testing/read-product-info (fn [_] {:minRequiredJavaVersion 25 :launch []})
                                   plugin-dev-tools.testing/detect-os (fn [] "Linux")
                                   plugin-dev-tools.testing/detect-architecture (fn [] "amd64")
                                   plugin-dev-tools.testing/find-launch-config (fn [& _]
                                                                                 {:mainClass "com.intellij.idea.Main"
                                                                                  :bootClassPathJarNames ["a.jar" "b.jar"]
                                                                                  :additionalJvmArguments ["-Dfoo=$IDE_HOME"]})
                                   plugin-dev-tools.testing/find-java-exec (fn [_] "/java/bin/java")
                                   plugin-dev-tools.testing/load-vm-options (fn [_] ["-Xmx2g"])]
                       (build/ide-params {:sandbox-dir (str sandbox-dir)})))
            params (json/read-str stdout :key-fn keyword)]
        (is (= 1 @compile-calls))
        (is (= {:sandbox-dir expected-sandbox} @prepared))
        (is (fs/exists? marker-file))
        (is (= "<recentProjects />" (slurp (str marker-file))))
        (is (= 1 (:version params)))
        (is (= (str sdk-dir "/bin") (:cwd params)))
        (is (= "/java/bin/java" (:javaPath params)))
        (is (= {:major 25 :jbr true} (:javaRequirements params)))
        (is (= "com.intellij.idea.Main" (:mainClass params)))
        (is (= [(str a-jar) (str b-jar)] (:classpathEntries params)))
        (is (= [] (:appArgs params)))
        (is (some #(= "-Xmx2g" %) (:vmArgs params)))
        (is (some #(= (str "-Dfoo=" sdk-dir) %) (:vmArgs params)))
        (is (some #(= "-Dsun.awt.disablegrab=true" %) (:vmArgs params)))
        (is (some #(= "-Dide.experimental.ui.onboarding=false" %) (:vmArgs params)))
        (is (some #(= (str "-Didea.config.path=" expected-sandbox "/config") %) (:vmArgs params))))
      (finally
        (fs/delete-tree sdk-dir)
        (fs/delete-tree sandbox-dir)))))

(deftest test-ide-params-includes-project-path-and-launcher-args
  (let [sdk-dir (fs/create-temp-dir {:prefix "sdk-"})
        sandbox-dir (fs/create-temp-dir {:prefix "sandbox-"})
        project-dir (fs/create-temp-dir {:prefix "manual-test-project-"})
        a-jar (fs/path sdk-dir "lib" "a.jar")]
    (try
      (fs/create-dirs (fs/parent a-jar))
      (spit (str a-jar) "")
      (let [stdout (with-out-str
                     (with-redefs [build/module-info (fn [_] [{:module "main"}])
                                   build/compile-module (fn [_] nil)
                                   build/prepare-sandbox (fn [_] nil)
                                   plugin-dev-tools.testing/find-intellij-sdk (fn [] (str sdk-dir))
                                   build/get-plugin-id (fn [] "com.example.plugin")
                                   plugin-dev-tools.testing/read-product-info (fn [_] {:launch []})
                                   plugin-dev-tools.testing/detect-os (fn [] "Linux")
                                   plugin-dev-tools.testing/detect-architecture (fn [] "amd64")
                                   plugin-dev-tools.testing/find-launch-config (fn [& _]
                                                                                 {:mainClass "com.intellij.idea.Main"
                                                                                  :bootClassPathJarNames ["a.jar"]
                                                                                  :additionalJvmArguments []})
                                   plugin-dev-tools.testing/find-java-exec (fn [_] "/java/bin/java")
                                   plugin-dev-tools.testing/load-vm-options (fn [_] [])]
                       (build/ide-params {:sandbox-dir (str sandbox-dir)
                                          :dont-reopen-projects? true
                                          :project-path (str project-dir)
                                          :app-args ["--line" "12"]})))
            params (json/read-str stdout :key-fn keyword)]
        (is (= ["dontReopenProjects" (str (fs/absolutize project-dir)) "--line" "12"]
               (:appArgs params))))
      (finally
        (fs/delete-tree sdk-dir)
        (fs/delete-tree sandbox-dir)
        (fs/delete-tree project-dir)))))

(deftest test-ide-params-defaults-sandbox-to-project-dot-sandbox-for-project-path
  (let [prepared (atom nil)
        sdk-dir (fs/create-temp-dir {:prefix "sdk-"})
        project-dir (fs/create-temp-dir {:prefix "manual-test-project-"})
        a-jar (fs/path sdk-dir "lib" "a.jar")
        expected-sandbox (str (fs/absolutize (fs/path project-dir ".sandbox")))]
    (try
      (fs/create-dirs (fs/parent a-jar))
      (spit (str a-jar) "")
      (let [stdout (with-out-str
                     (with-redefs [build/module-info (fn [_] [{:module "main"}])
                                   build/compile-module (fn [_] nil)
                                   build/prepare-sandbox (fn [args] (reset! prepared args))
                                   plugin-dev-tools.testing/find-intellij-sdk (fn [] (str sdk-dir))
                                   build/get-plugin-id (fn [] "com.example.plugin")
                                   plugin-dev-tools.testing/read-product-info (fn [_] {:launch []})
                                   plugin-dev-tools.testing/detect-os (fn [] "Linux")
                                   plugin-dev-tools.testing/detect-architecture (fn [] "amd64")
                                   plugin-dev-tools.testing/find-launch-config (fn [& _]
                                                                                 {:mainClass "com.intellij.idea.Main"
                                                                                  :bootClassPathJarNames ["a.jar"]
                                                                                  :additionalJvmArguments []})
                                   plugin-dev-tools.testing/find-java-exec (fn [_] "/java/bin/java")
                                   plugin-dev-tools.testing/load-vm-options (fn [_] [])]
                       (build/ide-params {:project-path (str project-dir)})))
            params (json/read-str stdout :key-fn keyword)]
        (is (= {:sandbox-dir expected-sandbox} @prepared))
        (is (some #(= (str "-Didea.config.path=" expected-sandbox "/config") %) (:vmArgs params)))
        (is (= ["dontReopenProjects" (str (fs/absolutize project-dir))] (:appArgs params))))
      (finally
        (fs/delete-tree sdk-dir)
        (fs/delete-tree project-dir)))))

(deftest test-ide-params-includes-debug-port-when-enabled
  (let [sdk-dir (fs/create-temp-dir {:prefix "sdk-"})
        sandbox-dir (fs/create-temp-dir {:prefix "sandbox-"})
        a-jar (fs/path sdk-dir "lib" "a.jar")]
    (try
      (fs/create-dirs (fs/parent a-jar))
      (spit (str a-jar) "")
      (let [stdout (with-out-str
                     (with-redefs [build/module-info (fn [_] [{:module "main"}])
                                   build/compile-module (fn [_] nil)
                                   build/prepare-sandbox (fn [_] nil)
                                   plugin-dev-tools.testing/find-intellij-sdk (fn [] (str sdk-dir))
                                   build/get-plugin-id (fn [] "com.example.plugin")
                                   plugin-dev-tools.testing/read-product-info (fn [_] {:launch []})
                                   plugin-dev-tools.testing/detect-os (fn [] "Linux")
                                   plugin-dev-tools.testing/detect-architecture (fn [] "amd64")
                                   plugin-dev-tools.testing/find-launch-config (fn [& _]
                                                                                 {:mainClass "com.intellij.idea.Main"
                                                                                  :bootClassPathJarNames ["a.jar"]
                                                                                  :additionalJvmArguments []})
                                   plugin-dev-tools.testing/find-java-exec (fn [_] "/java/bin/java")
                                   plugin-dev-tools.testing/load-vm-options (fn [_] [])
                                   build/find-free-port (fn [] 43123)]
                       (build/ide-params {:debug true
                                          :sandbox-dir (str sandbox-dir)})))
            params (json/read-str stdout :key-fn keyword)]
        (is (= 43123 (:debugPort params)))
        (is (some #(= "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:43123" %)
                  (:vmArgs params))))
      (finally
        (fs/delete-tree sdk-dir)
        (fs/delete-tree sandbox-dir)))))

(defn- updated-plugin-xml
  [{:keys [idea-version platform-version]}]
  (let [base-dir (fs/create-temp-dir {:prefix "plugin-xml-"})
        target (fs/path base-dir "out")
        plugin-xml (fs/path target "META-INF" "plugin.xml")
        description (fs/path base-dir "description.html")]
    (try
      (fs/create-dirs (fs/parent plugin-xml))
      (spit (str plugin-xml)
            (str "<idea-plugin>\n"
                 "  <version>0.0.0</version>\n"
                 "  <idea-version since-build=\"251.0\" until-build=\"251.*\"/>\n"
                 "  <description>old</description>\n"
                 "</idea-plugin>\n"))
      (spit (str description) "<p>Hello</p>\n")
      (with-redefs [build/jj-revision (fn [_] "abc123")]
        (build/update-plugin-xml {:target           (str target)
                                  :plugin-version   "1.2.3"
                                  :base-dir         (str base-dir)
                                  :description-path "description.html"
                                  :plugin-xml-path  (str plugin-xml)
                                  :idea-version     idea-version
                                  :platform-version platform-version}))
      (slurp (str plugin-xml))
      (finally
        (fs/delete-tree base-dir)))))

(deftest test-update-plugin-xml-replaces-idea-version-for-2025-3-and-newer
  (let [xml (updated-plugin-xml {:idea-version "2025.3-eap"})]
    (is (re-find #"<idea-version since-build=\"253\.0\" until-build=\"253\.\*\" strict-until-build=\"253\.\*\"/>"
                 xml))))

(deftest test-update-plugin-xml-omits-strict-until-build-before-2025-3
  (let [xml (updated-plugin-xml {:platform-version "252"})]
    (is (re-find #"<idea-version since-build=\"252\.0\" until-build=\"252\.\*\"/>"
                 xml))
    (is (not (re-find #"strict-until-build" xml)))))
