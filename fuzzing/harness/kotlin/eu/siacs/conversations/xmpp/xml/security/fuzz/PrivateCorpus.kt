package eu.siacs.conversations.xmpp.xml.security.fuzz

import java.io.File

/**
 * Private regression inputs: reproducers of security findings that are kept outside the
 * repository. The directory comes from `LIBRESPAN_PRIVATE_SECURITY_CORPUS` and has this layout:
 *
 *  * `xml/`      raw documents (Jazzer artifacts of the Normal and Tiny targets),
 *  * `chunked/`  `[plan length][plan bytes][xml]` files (artifacts of the chunked targets).
 *
 * Nothing here skips: a missing, empty, misplaced or in-repository corpus is an error, because the
 * private suite is only ever started on purpose.
 */
internal object PrivateCorpus {
    const val ENVIRONMENT_VARIABLE = "LIBRESPAN_PRIVATE_SECURITY_CORPUS"

    /** [raw] is the file as a fuzzer saved it; [chunked] says it uses the `[plan][xml]` layout. */
    class Input(val name: String, val raw: ByteArray, val chunked: Boolean) {
        val decoded: ChunkedInput
            get() = if (chunked) ChunkedInput.decode(raw) else ChunkedInput(ChunkPlan.WHOLE, raw)
    }

    fun load(directory: String?, repositoryRoot: File): List<Input> {
        if (directory.isNullOrBlank()) {
            error(
                "private regression corpus not configured: set $ENVIRONMENT_VARIABLE to a " +
                    "directory outside the repository (see fuzzing/INVARIANTS.md)"
            )
        }

        val root = File(directory).canonicalFile
        check(root.isDirectory) { "private regression corpus is not a directory: $root" }

        val repository = repositoryRoot.canonicalFile
        check(root != repository && !root.startsWith(repository)) {
            "private regression corpus must be outside the repository ($repository): $root"
        }

        val unexpected = root.listFiles().orEmpty()
            .filter { it.name !in setOf("xml", "chunked") && !it.name.startsWith("README") }
        check(unexpected.isEmpty()) {
            "unexpected entries in the private corpus (use xml/ and chunked/): " +
                unexpected.joinToString { it.name }
        }

        val inputs = ArrayList<Input>()

        File(root, "xml").walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach {
            inputs.add(Input("xml/" + it.relativeTo(File(root, "xml")).path, it.readBytes(), false))
        }

        File(root, "chunked").walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach {
            inputs.add(
                Input("chunked/" + it.relativeTo(File(root, "chunked")).path, it.readBytes(), true)
            )
        }

        check(inputs.isNotEmpty()) { "private regression corpus is empty: $root" }
        return inputs
    }
}
