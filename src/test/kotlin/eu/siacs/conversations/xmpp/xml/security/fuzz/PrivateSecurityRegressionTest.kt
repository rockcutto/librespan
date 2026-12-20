package eu.siacs.conversations.xmpp.xml.security.fuzz

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Private regression suite: security-finding reproducers kept outside the repository, replayed on
 * the Android platform parser.
 *
 * It is not part of the public test run. build.gradle excludes this class unless Gradle is started
 * with `-PprivateSecurityTests`, and then runs only this class:
 *
 *     LIBRESPAN_PRIVATE_SECURITY_CORPUS=/path/outside/repo \
 *         ./gradlew testConversationsFreeDebugUnitTest -PprivateSecurityTests
 *
 * Started on purpose, it never skips: an unset, missing, empty or in-repository corpus fails.
 * The same corpus is replayed on the standalone parser by `./gradlew -p fuzzing replayPrivate`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class PrivateSecurityRegressionTest {

    @Test
    fun everyPrivateInputHoldsEveryInvariantOnTheAndroidParser() {
        val inputs = PrivateCorpus.load(
            System.getenv(PrivateCorpus.ENVIRONMENT_VARIABLE),
            File(".").canonicalFile
        )

        val failures = ArrayList<String>()

        for (profile in Profile.ALL) {
            val reference = Checker(AndroidParserEnvs.env(profile))

            for (input in inputs) {
                val decoded = input.decoded
                val plans = ChunkPlan.STANDARD + decoded.plan

                try {
                    reference.checkInput(decoded.xml, plans)
                    for (size in listOf(16, 128, 1024)) {
                        reference.checkAgainst(decoded.xml, AndroidParserEnvs.env(profile, size))
                    }
                } catch (e: InvariantViolation) {
                    failures.add("${profile.name}/${input.name}: ${e.message}")
                }
            }
        }

        assertEquals(failures.joinToString("\n"), 0, failures.size)
    }
}
