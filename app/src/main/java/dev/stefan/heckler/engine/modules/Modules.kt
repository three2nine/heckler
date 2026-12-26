package dev.stefan.heckler.engine.modules

/** Creates the full set of stress modules keyed by stressor id. */
fun createStressModules(): Map<String, StressModule> = linkedMapOf(
    "cpu" to CpuStressModule(),
    "memory" to MemoryStressModule(),
    "storage" to StorageStressModule(),
    "system" to SystemStressModule(),
    "audio" to AudioStressModule(),
    "network" to NetworkStressModule(),
    "gpu" to GpuStressModule()
)
