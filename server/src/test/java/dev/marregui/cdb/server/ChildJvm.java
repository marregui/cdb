package dev.marregui.cdb.server;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

import dev.marregui.cdb.CdbServe;

/// The launcher in a JVM of its own, as a service runs it, on the class path of the tests and with the agents of this
/// JVM: what a child runs is then in the coverage record too, when it ends by itself or by a stop signal.
public final class ChildJvm {

    private static final String AGENT = "-javaagent:";

    private ChildJvm() {
    }

    /// A process of `CdbServe` with `args`, not started, in this JVM's working folder.
    public static ProcessBuilder serve(final String... args) {
        final List<String> command = java();
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), CdbServe.class.getName()));
        command.addAll(List.of(args));
        return new ProcessBuilder(command);
    }

    /// This JVM's launcher and agents, to which options, a class path and a main class are added.
    static List<String> java() {
        final List<String> command = new ArrayList<>();
        command.add(ProcessHandle.current().info().command().orElseThrow());
        for (final String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (argument.startsWith(AGENT)) {
                // without a session id the coverage agent looks up the host's name, which can take seconds
                command.add(argument.contains("jacoco") ? argument + ",sessionid=child" : argument);
            }
        }
        return command;
    }
}
