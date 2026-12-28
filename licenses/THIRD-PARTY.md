# Third-party components

comando is under the [Apache License 2.0](../LICENSE). Its release packages also carry the components below, each under
its own licence. The full texts are the files beside this one, copied from each component's jar or repository. Where a
component states no copyright line, the holder named is the organisation or the authors its published project file
names.

1. [Libraries](#1-libraries)
2. [The Java runtime and JavaFX's native libraries](#2-the-java-runtime-and-javafxs-native-libraries)
3. [What cdb carries](#3-what-cdb-carries)

## 1. Libraries

One row per jar of the package's library folder, comando's own seven (`app`, `claude`, `core`, `db`, `mcp`, `tools`,
`ui`) left out.

| Component | Version | Copyright holder | Licence | Source |
|---|---|---|---|---|
| annotations (JetBrains) | 26.1.0 | JetBrains s.r.o. | [Apache-2.0](Apache-2.0) | <https://github.com/JetBrains/java-annotations> |
| cdb | 1.14.0 | Miguel Arregui | [Apache-2.0](Apache-2.0); [what it carries](#3-what-cdb-carries) | <https://github.com/marregui/cdb> |
| commonmark, commonmark-ext-gfm-tables | 0.31.0 | Atlassian Pty Ltd | BSD-2-Clause: [text](commonmark) | <https://github.com/commonmark/commonmark-java> |
| flatlaf | 3.7.2 | FormDev Software GmbH | [Apache-2.0](Apache-2.0) | <https://github.com/JFormDesigner/FlatLaf> |
| javafx-base, javafx-controls, javafx-graphics, javafx-media, javafx-swing, javafx-web | 25.0.4 | Oracle and/or its affiliates | [GPL-2.0 with the Classpath Exception](GPL-2.0-with-classpath-exception), [notes](openjdk-notes); [native libraries](#2-the-java-runtime-and-javafxs-native-libraries) | <https://github.com/openjdk/jfx25u> |
| jediterm-core, jediterm-ui | 3.76 | JetBrains s.r.o. | [LGPL-3.0](LGPL-3.0) (which adds to [GPL-3.0](GPL-3.0)) or [Apache-2.0](Apache-2.0) | <https://github.com/JetBrains/jediterm> |
| jna, jna-platform | 5.19.1 | Timothy Wall and the JNA community; libffi: Anthony Green, Red Hat, Inc. and others | [LGPL-2.1](LGPL-2.1) or later, or [Apache-2.0](Apache-2.0); libffi MIT: [text](libffi) | <https://github.com/java-native-access/jna> |
| jsvg | 2.2.0 | Jannis Weis | MIT: [text](jsvg) | <https://github.com/weisJ/jsvg> |
| kotlin-stdlib | 2.4.20 | JetBrains s.r.o. and respective authors and developers | [Apache-2.0](Apache-2.0), [notice](kotlin-notice) | <https://github.com/JetBrains/kotlin> |
| postgresql | 42.7.14 | PostgreSQL Global Development Group; OnGres, Inc. (scram-client and scram-common 3.2, saslprep and stringprep 2.2) | BSD-2-Clause: [driver](postgresql-jdbc), [OnGres parts](postgresql-jdbc-ongres) | <https://github.com/pgjdbc/pgjdbc> |
| pty4j | 0.14.0 | JetBrains s.r.o.; J.W. Janssen (JPty) | [EPL-1.0](EPL-1.0), [notice](pty4j-notice) | <https://github.com/JetBrains/pty4j> |
| winpty, inside pty4j | not stated | Ryan Prichard | MIT: [text](winpty) | <https://github.com/rprichard/winpty> |
| OpenConsole and conpty, inside pty4j | not stated | Microsoft Corporation | MIT: [text](openconsole) | <https://github.com/microsoft/terminal> |
| rsyntaxtextarea | 4.0.1 | Robert Futrell | BSD-3-Clause: [text](rsyntaxtextarea) | <https://github.com/bobbylight/RSyntaxTextArea> |
| slf4j-api, slf4j-jdk14 | 2.0.20 | QOS.ch | MIT: [text](slf4j) | <https://github.com/qos-ch/slf4j> |

## 2. The Java runtime and JavaFX's native libraries

Each package carries a Java 25 runtime, cut with `jlink` from Eclipse Temurin. It keeps the notices of its own parts in
the package, in the runtime's `legal/<module>/` folders.

| Component | Version | Copyright holder | Licence | Source |
|---|---|---|---|---|
| Eclipse Temurin (OpenJDK) | 25; the runtime's `release` file names the update | Oracle and/or its affiliates; the notices in `legal/` | [GPL-2.0 with the Classpath Exception](GPL-2.0-with-classpath-exception), [notes](openjdk-notes) | <https://github.com/adoptium/jdk25u> |

JavaFX's jars hold native libraries built from the parts below. The version and the holder of each are in its file.

| Part of JavaFX | Text |
|---|---|
| GLib | [javafx-glib](javafx-glib) |
| GStreamer | [javafx-gstreamer](javafx-gstreamer) |
| ICU, in WebKit | [javafx-icu_web](javafx-icu_web) |
| JPEG library | [javafx-jpeg_fx](javafx-jpeg_fx) |
| libffi | [javafx-libffi](javafx-libffi) |
| libxml2 | [javafx-libxml2](javafx-libxml2) |
| libxslt | [javafx-libxslt](javafx-libxslt) |
| Mesa 3D headers | [javafx-mesa3d](javafx-mesa3d) |
| PipeWire headers | [javafx-pipewire](javafx-pipewire) |
| WebKit | [javafx-webkit](javafx-webkit) |

## 3. What cdb carries

The cdb jar holds its dependencies inside, most under package names of its own. The table lists the components the jar
names, and those nested in them whose version is known. The notices they ask to be passed on are in
[cdb-notices](cdb-notices).

| Component | Version | Copyright holder | Licence | Source |
|---|---|---|---|---|
| aircompressor | 2.0.3 | the Airlift project; Snappy parts Dain Sundstrom and others | [Apache-2.0](Apache-2.0), [notice](cdb-aircompressor-notice) | <https://github.com/airlift/aircompressor> |
| avro | 1.11.5 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://github.com/apache/avro> |
| commons-cli | 1.9.0 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://gitbox.apache.org/repos/asf?p=commons-cli> |
| commons-codec | 1.15 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://github.com/apache/commons-codec> |
| commons-collections4 | 4.4 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://git-wip-us.apache.org/repos/asf?p=commons-collections> |
| commons-compress | 1.26.1 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://gitbox.apache.org/repos/asf?p=commons-compress> |
| commons-configuration2 | 2.10.1 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://gitbox.apache.org/repos/asf?p=commons-configuration> |
| commons-io | 2.16.1 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://gitbox.apache.org/repos/asf?p=commons-io> |
| commons-lang3 | 3.18.0 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://gitbox.apache.org/repos/asf/commons-lang> |
| commons-logging | 1.3.0 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://gitbox.apache.org/repos/asf/commons-logging> |
| commons-math3 | 3.6.1 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://git-wip-us.apache.org/repos/asf?p=commons-math> |
| commons-net | 3.9.0 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://gitbox.apache.org/repos/asf/commons-net> |
| commons-pool | 1.6 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://commons.apache.org/proper/commons-pool/> |
| commons-text | 1.14.0 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://gitbox.apache.org/repos/asf?p=commons-text> |
| curator-client, curator-framework, curator-recipes | 5.2.0 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://github.com/apache/curator> |
| dnsjava | 3.6.1 | Brian Wellington; VeriSign; the dnsjava authors | BSD-3-Clause: [text](cdb-dnsjava) | <https://github.com/dnsjava/dnsjava> |
| error_prone_annotations | 2.36.0 | Google LLC | [Apache-2.0](Apache-2.0) | <https://github.com/google/error-prone> |
| failsafe | 2.4.4 | Jonathan Halterman | [Apache-2.0](Apache-2.0) | <https://github.com/failsafe-lib/failsafe> |
| failureaccess | 1.0.3 | The Guava authors (Google) | [Apache-2.0](Apache-2.0) | <https://github.com/google/guava> |
| fastutil | 8.5.19 | Sebastiano Vigna | [Apache-2.0](Apache-2.0) | <https://github.com/vigna/fastutil> |
| gson | 2.9.0 | Google Inc. | [Apache-2.0](Apache-2.0) | <https://github.com/google/gson> |
| guava | 33.4.8-jre | The Guava authors (Google) | [Apache-2.0](Apache-2.0) | <https://github.com/google/guava> |
| hadoop-annotations, hadoop-auth, hadoop-client-api, hadoop-client, hadoop-common, hadoop-hdfs-client, hadoop-mapreduce-client-common, hadoop-mapreduce-client-core, hadoop-mapreduce-client-jobclient, hadoop-yarn-api, hadoop-yarn-client, hadoop-yarn-common | 3.5.0 | The Apache Software Foundation; the bundled parts' authors | [Apache-2.0](Apache-2.0) and [its bundled parts'](cdb-hadoop) | <https://github.com/apache/hadoop> |
| hadoop-shaded-guava, hadoop-shaded-protobuf_3_25 | 1.5.0 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://github.com/apache/hadoop-thirdparty> |
| httpclient | 4.5.13 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://github.com/apache/httpcomponents-client> |
| httpcore | 4.4.13 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://github.com/apache/httpcomponents-core> |
| j2objc-annotations | 3.0.0 | Google Inc. | [Apache-2.0](Apache-2.0) | <https://github.com/google/j2objc> |
| jackson-annotations | 2.18.6 | Tatu Saloranta (FasterXML) | [Apache-2.0](Apache-2.0) | <https://github.com/FasterXML/jackson-annotations> |
| jackson-core | 2.18.6 | Tatu Saloranta; Werner Randelshofer (number parsing) | [Apache-2.0](Apache-2.0); number parsing MIT and others: [FastDoubleParser](cdb-jackson-fastdoubleparser), [Schubfach](cdb-jackson-schubfach) | <https://github.com/FasterXML/jackson-core> |
| jackson-core | 2.22.4 | Tatu Saloranta; Werner Randelshofer (number parsing) | [Apache-2.0](Apache-2.0); number parsing MIT and others: [FastDoubleParser](cdb-jackson-fastdoubleparser), [Schubfach](cdb-jackson-schubfach) | <https://github.com/FasterXML/jackson-core> |
| jackson-databind | 2.18.6 | Tatu Saloranta (FasterXML) | [Apache-2.0](Apache-2.0) | <https://github.com/FasterXML/jackson-databind> |
| jackson-jaxrs-base, jackson-jaxrs-json-provider | 2.18.6 | Tatu Saloranta (FasterXML) | [Apache-2.0](Apache-2.0) | <https://github.com/FasterXML/jackson-jaxrs-providers> |
| jackson-module-jaxb-annotations | 2.18.6 | Tatu Saloranta (FasterXML) | [Apache-2.0](Apache-2.0) | <https://github.com/FasterXML/jackson-modules-base> |
| jakarta.activation-api | 1.2.1 | Oracle and/or its affiliates | EDL-1.0: [text](cdb-jakarta-activation) | <https://github.com/eclipse-ee4j/jaf> |
| jakarta.servlet-api | 4.0.4 | Oracle and/or its affiliates; Eclipse Foundation | [EPL-2.0](EPL-2.0) or [GPL-2.0 with the Classpath Exception](GPL-2.0-with-classpath-exception) | <https://github.com/eclipse-ee4j/servlet-api> |
| jakarta.servlet.jsp-api | 2.3.6 | Oracle and/or its affiliates; Eclipse Foundation | [EPL-2.0](EPL-2.0) or [GPL-2.0 with the Classpath Exception](GPL-2.0-with-classpath-exception) | <https://github.com/eclipse-ee4j/jsp-api> |
| jakarta.ws.rs-api | 2.1.6 | Oracle and/or its affiliates; Eclipse Foundation | [EPL-2.0](EPL-2.0) or [GPL-2.0 with the Classpath Exception](GPL-2.0-with-classpath-exception) | <https://github.com/eclipse-ee4j/jaxrs-api> |
| jakarta.xml.bind-api | 2.3.3 | Oracle and/or its affiliates | EDL-1.0: [text](cdb-jakarta-xml-bind) | <https://github.com/eclipse-ee4j/jaxb-api> |
| javax.annotation-api | 1.3.2 | Oracle and/or its affiliates (GlassFish Community) | CDDL or GPL-2.0 with the Classpath Exception: [text](cdb-javax-annotation) | <https://github.com/javaee/javax.annotation> |
| jcip-annotations | 1.0-1 | Stephen Connolly | [Apache-2.0](Apache-2.0) | <https://github.com/stephenc/jcip-annotations> |
| jline-builtins, jline-reader, jline-remote-ssh, jline-remote-telnet, jline-style, jline-terminal-jansi, jline-terminal-jna, jline-terminal, jline | 3.9.0 | the original author or authors of JLine | BSD-3-Clause: [text](cdb-jline) | <https://github.com/jline/jline3> |
| jsch | 0.1.55 | Atsuhiko Yamanaka, JCraft, Inc. | BSD-3-Clause: [text](cdb-jsch) | <http://www.jcraft.com/jsch/> |
| jsr305 | 3.0.2 | the JSR 305 project (FindBugs) | [Apache-2.0](Apache-2.0) | <https://code.google.com/p/jsr-305/> |
| jts-core | 1.20.0 | Martin Davis and the JTS contributors | [EPL-2.0](EPL-2.0) or EDL-1.0: [text](cdb-jts) | <https://github.com/locationtech/jts> |
| kerb-core, kerb-crypto, kerb-util, kerby-asn1, kerby-config, kerby-pkix, kerby-util | 2.0.3 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://github.com/apache/directory-kerby> |
| libthrift | 0.25.0 | The Apache Software Foundation | [Apache-2.0](Apache-2.0) | <https://github.com/apache/thrift> |
| listenablefuture | 9999.0 (empty) | The Guava authors (Google) | [Apache-2.0](Apache-2.0) | <https://github.com/google/guava> |
| nimbus-jose-jwt | 10.4 | Connect2id Ltd. | [Apache-2.0](Apache-2.0) | <https://bitbucket.org/connect2id/nimbus-jose-jwt> |
| parquet-column, parquet-common, parquet-encoding, parquet-format-structures, parquet-hadoop, parquet-jackson | 1.18.2 | The Apache Software Foundation; Twitter, Daniel Lemire (parts) | [Apache-2.0](Apache-2.0) and [its bundled parts'](cdb-parquet) | <https://github.com/apache/parquet-java> |
| protobuf-java | 3.25 | Google Inc. | BSD-3-Clause: [text](cdb-protobuf) | <https://github.com/protocolbuffers/protobuf> |
| re2j | 1.1 | The Go Authors | BSD-3-Clause (the Go licence): [text](cdb-re2j) | <https://github.com/google/re2j> |
| slf4j-api, slf4j-jdk14 | 2.0.20 | QOS.ch | MIT: [text](slf4j) | <https://github.com/qos-ch/slf4j> |
| stax2-api | 4.2.1 | FasterXML, LLC | BSD-2-Clause: [text](cdb-stax2) | <https://github.com/FasterXML/stax2-api> |
| websocket-api, websocket-client, websocket-common, jetty-client, jetty-http, jetty-io, jetty-util-ajax, jetty-webapp, jetty-xml | 9.4.58.v20250814 | Mort Bay Consulting Pty Ltd. | [Apache-2.0](Apache-2.0) or [EPL-1.0](EPL-1.0) | <https://github.com/jetty/jetty.project> |
| woodstox-core | 5.4.0 | Tatu Saloranta (FasterXML) | [Apache-2.0](Apache-2.0) | <https://github.com/FasterXML/woodstox> |
| zero-allocation-hashing | 0.27ea1 | the OpenHFT authors | [Apache-2.0](Apache-2.0) | <https://github.com/OpenHFT/zero-allocation-hashing> |

Nested in these without a version: Guava again, inside Curator; Gson and jcip-annotations again, inside Nimbus JOSE+JWT;
the Checker Framework's annotations (the Checker Framework developers, MIT: [text](cdb-checker-framework),
<https://github.com/typetools/checker-framework>) and JSpecify's (The JSpecify Authors, [Apache-2.0](Apache-2.0),
<https://github.com/jspecify/jspecify>), inside Guava.
