package eu.siacs.conversations.xmpp.xml.security.fuzz;

import com.code_intelligence.jazzer.api.FuzzerSecurityIssueHigh;
import com.code_intelligence.jazzer.api.HookType;
import com.code_intelligence.jazzer.api.Jazzer;
import com.code_intelligence.jazzer.api.MethodHook;
import java.lang.invoke.MethodHandle;
import java.util.function.Supplier;

/** Synchronous call-site guards loaded by Jazzer from a separate JAR. */
public final class AcceptSideEffectHooks {
    private static final ThreadLocal<Boolean> ACCEPTING = new ThreadLocal<>();

    private AcceptSideEffectHooks() {}

    public static <T> T duringAcceptance(final Supplier<T> call) {
        ACCEPTING.set(true);
        try {
            return call.get();
        } finally {
            ACCEPTING.remove();
        }
    }

    private static void rejectCall(final String api) {
        if (Boolean.TRUE.equals(ACCEPTING.get())) {
            // Use the hook API so a catch in the code under test cannot hide the finding.
            Jazzer.reportFindingFromHook(new FuzzerSecurityIssueHigh("XMPP acceptance invoked " + api));
        }
    }

    @MethodHook(type = HookType.BEFORE, targetClassName = "java.net.Socket", targetMethod = "<init>")
    public static void socket(MethodHandle handle, Object receiver, Object[] args, int hookId) {
        rejectCall("Socket.<init>");
    }

    @MethodHook(type = HookType.BEFORE, targetClassName = "java.nio.file.Files", targetMethod = "newInputStream")
    public static void file(MethodHandle handle, Object receiver, Object[] args, int hookId) {
        rejectCall("Files.newInputStream");
    }

    @MethodHook(type = HookType.BEFORE, targetClassName = "java.lang.ProcessBuilder", targetMethod = "start")
    public static void process(MethodHandle handle, Object receiver, Object[] args, int hookId) {
        rejectCall("ProcessBuilder.start");
    }

    @MethodHook(type = HookType.BEFORE, targetClassName = "javax.naming.InitialContext", targetMethod = "<init>")
    @MethodHook(type = HookType.BEFORE, targetClassName = "javax.naming.InitialContext", targetMethod = "lookup")
    @MethodHook(type = HookType.BEFORE, targetClassName = "javax.naming.InitialContext", targetMethod = "doLookup")
    public static void naming(MethodHandle handle, Object receiver, Object[] args, int hookId) {
        rejectCall("InitialContext");
    }

    @MethodHook(type = HookType.BEFORE, targetClassName = "javax.xml.stream.XMLInputFactory", targetMethod = "newInstance")
    @MethodHook(type = HookType.BEFORE, targetClassName = "javax.xml.stream.XMLInputFactory", targetMethod = "newFactory")
    @MethodHook(type = HookType.BEFORE, targetClassName = "javax.xml.stream.XMLInputFactory", targetMethod = "newDefaultFactory")
    @MethodHook(type = HookType.BEFORE, targetClassName = "javax.xml.stream.XMLInputFactory", targetMethod = "createXMLStreamReader")
    @MethodHook(type = HookType.BEFORE, targetClassName = "javax.xml.stream.XMLInputFactory", targetMethod = "createXMLEventReader")
    public static void stax(MethodHandle handle, Object receiver, Object[] args, int hookId) {
        rejectCall("XMLInputFactory");
    }
}
