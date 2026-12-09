package ru.prootonte

data class ContainerResourceLimits(
    val maxProcesses: Int = 256,
    val ramLimitMb: Int = 2048,
    val cpuNice: Int = 0,
) {
    init {
        require(maxProcesses in MIN_PROCESSES..MAX_PROCESSES)
        require(ramLimitMb in MIN_RAM_MB..MAX_RAM_MB)
        require(cpuNice in MIN_NICE..MAX_NICE)
    }

    companion object {
        const val MIN_PROCESSES = 64
        const val MAX_PROCESSES = 1024
        const val MIN_RAM_MB = 512
        const val MAX_RAM_MB = 8192
        const val MIN_NICE = 0
        const val MAX_NICE = 19
    }
}
