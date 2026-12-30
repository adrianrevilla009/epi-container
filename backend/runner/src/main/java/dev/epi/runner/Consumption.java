package dev.epi.runner;

/**
 * How much of its machine a container uses now, as its agent says. What is not known is 0.
 *
 * @param cpuMillis all the CPU time since its start
 * @param outOfMemory how many programs were ended because the memory was full
 * @param diskBytes of the disk that has the project folder
 */
public record Consumption(
        long cpuMillis, long memoryBytes, long memoryLimitBytes, long outOfMemory, long diskBytes, long diskTotalBytes) {}
