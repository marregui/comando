package dev.marregui.comando.app;

import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import static org.assertj.core.api.Assertions.assertThat;

/// [NativeThreads] names the threads the JVM did not start, for `ThreadBudgetTest`'s failure message.
/// - from `sample`'s call graph, each thread whose native name is not `Java: …`, with the libraries on its stack
/// - live on macOS, this process's main thread, which the JVM's launcher does not name `Java: …`
class NativeThreadsTest {

    /// A call graph of three threads as `sample` writes it: one the JVM started, two it did not.
    @Test
    void listsTheThreadsTheJvmDidNotStartWithTheirLibraries() {
        final List<String> graph = List.of(
                "Call graph:",
                "    792 Thread_100   DispatchQueue_1: com.apple.main-thread  (serial)",
                "    + 792 start  (in dyld) + 6076  [0x1]",
                "    +   792 CFRunLoopRun  (in CoreFoundation) + 12  [0x2]",
                "    792 Thread_101: Java: Test worker",
                "    + 792 thread_start  (in libsystem_pthread.dylib) + 8  [0x3]",
                "    792 Thread_102",
                "    + 792 callback  (in libjnidispatch.jnilib) + 40  [0x4]",
                "    +   792 __workq_kernreturn  (in libsystem_kernel.dylib) + 8  [0x5]",
                "",
                "Total number in stack (recursive counted multiple, when >=5):",
                "        3       start  (in dyld) + 6076  [0x1]");

        assertThat(NativeThreads.notTheJvms(graph)).isEqualTo(
                "    Thread_100   DispatchQueue_1: com.apple.main-thread  (serial) in [CoreFoundation, dyld]\n"
                        + "    Thread_102 in [libjnidispatch.jnilib, libsystem_kernel.dylib]\n");
    }

    /// The live view of this JVM on macOS names its main thread, which native code started.
    @Test
    @EnabledOnOs(OS.MAC)
    void theLiveViewNamesTheMainThreadOnMacOs() {
        assertThat(NativeThreads.describe().toLowerCase(Locale.ROOT)).contains("com.apple.main-thread");
    }
}
