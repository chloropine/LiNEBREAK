package cc.linebreak.feature.system.update

/** Semantic version parser/comparator aligned with GitHub release tags (`v<major>.<minor>.<patch>`). */
data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<String> = emptyList(),
) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
        if (prerelease.isEmpty()) return 1
        if (other.prerelease.isEmpty()) return -1
        val limit = minOf(prerelease.size, other.prerelease.size)
        for (index in 0 until limit) {
            val left = prerelease[index]
            val right = other.prerelease[index]
            val leftNum = left.toLongOrNull()
            val rightNum = right.toLongOrNull()
            val order = when {
                leftNum != null && rightNum != null -> leftNum.compareTo(rightNum)
                leftNum != null -> -1
                rightNum != null -> 1
                else -> left.compareTo(right)
            }
            if (order != 0) return order
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    companion object {
        private val numericComponent = Regex("0|[1-9][0-9]*")
        private val preIdentifier = Regex("[0-9A-Za-z-]+")
        private val buildIdentifier = Regex("[0-9A-Za-z-]+")

        fun parse(raw: String): SemVer? {
            val normalized = raw.trim().removePrefix("v").removePrefix("V")
            if (normalized.isEmpty()) return null
            val plusSplit = normalized.split('+', limit = 2)
            if (plusSplit.size == 2) {
                val buildParts = plusSplit[1].split('.')
                if (buildParts.any { !buildIdentifier.matches(it) }) return null
            }
            val dashSplit = plusSplit[0].split('-', limit = 2)
            val core = dashSplit[0].split('.')
            if (core.size != 3) return null
            val numbers = core.map { segment ->
                if (!numericComponent.matches(segment)) return null
                segment.toIntOrNull() ?: return null
            }
            val pre = if (dashSplit.size == 2) {
                dashSplit[1].split('.').also { parts ->
                    if (parts.any { !preIdentifier.matches(it) }) return null
                }
            } else {
                emptyList()
            }
            return SemVer(numbers[0], numbers[1], numbers[2], pre)
        }

        fun isNewer(candidate: String, current: String): Boolean {
            val parsedCandidate = parse(candidate) ?: return false
            val parsedCurrent = parse(current) ?: return false
            return parsedCandidate > parsedCurrent
        }
    }
}

data class AppUpdateRelease(
    val tag: String,
    val version: String,
    val notes: String,
    val apkName: String,
    val apkSize: Long,
    val apkUrl: String,
    val checksumName: String,
    val checksumUrl: String,
)

enum class AppUpdateFailureKind {
    CheckFailed,
    DownloadFailed,
    ChecksumMismatch,
    PermissionDenied,
    InstallLaunchFailed,
}

sealed interface AppUpdateStage {
    data object Idle : AppUpdateStage
    data object Checking : AppUpdateStage
    data class UpToDate(val currentVersion: String) : AppUpdateStage
    data class Available(val currentVersion: String, val release: AppUpdateRelease) : AppUpdateStage
    data class Downloading(
        val currentVersion: String,
        val release: AppUpdateRelease,
        val bytesReceived: Long,
        val totalBytes: Long,
    ) : AppUpdateStage {
        val fraction: Float
            get() = if (totalBytes > 0L) {
                (bytesReceived.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            } else {
                0f
            }
    }

    data class Verifying(val currentVersion: String, val release: AppUpdateRelease) : AppUpdateStage
    data class ReadyToInstall(val currentVersion: String, val release: AppUpdateRelease, val apkPath: String) : AppUpdateStage
    data class NeedsInstallPermission(val currentVersion: String, val release: AppUpdateRelease, val apkPath: String) : AppUpdateStage
    data class Installing(val currentVersion: String, val release: AppUpdateRelease, val apkPath: String) : AppUpdateStage
    data class Failed(
        val currentVersion: String,
        val release: AppUpdateRelease?,
        val kind: AppUpdateFailureKind,
        val apkPath: String? = null,
    ) : AppUpdateStage
}

data class AppUpdateState(
    val stage: AppUpdateStage = AppUpdateStage.Idle,
    val promptVisible: Boolean = false,
)

class AppUpdateChecksumException : Exception("SHA-256 checksum mismatch")

private val sha256LinePattern = Regex("^([0-9a-fA-F]{64}) [ *](.+)$")

/** Parses `<64-hex>  <assetName>` or `<64-hex> *<assetName>` from a `.sha256` file. */
fun parseSha256Checksum(contents: String, assetName: String): String? {
    val line = contents.trimEnd('\r', '\n')
    val match = sha256LinePattern.matchEntire(line) ?: return null
    if (match.groupValues[2] != assetName) return null
    return match.groupValues[1].lowercase()
}
