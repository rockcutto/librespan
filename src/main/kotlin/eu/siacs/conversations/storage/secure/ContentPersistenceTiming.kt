package eu.siacs.conversations.storage.secure

import eu.siacs.conversations.services.ContentPersistenceDiagnostics
import eu.siacs.conversations.services.ContentPersistenceDiagnostics.Stage

internal inline fun <T> persistenceStage(stage: Stage, monitor: Any? = null, work: () -> T): T {
    val span = ContentPersistenceDiagnostics.begin(stage, monitor)
    try {
        return work()
    } finally {
        ContentPersistenceDiagnostics.end(span)
    }
}

internal inline fun <T> coordinatorMonitor(monitor: Any, work: () -> T): T {
    val waiting = ContentPersistenceDiagnostics.begin(Stage.COORDINATOR_WAIT, monitor)
    synchronized(monitor) {
        ContentPersistenceDiagnostics.end(waiting)
        return persistenceStage(Stage.COORDINATOR_HOLD, monitor, work)
    }
}
