package dev.aerolith.api;

/**
 * Cost of the gas simulation in one level.
 *
 * @param nozzles                 how many nozzles are being simulated
 * @param groups                  how many gas domains they share: nozzles whose outlets are close share one, so a cluster of
 *                                engines on a pad is one domain, not one per engine
 * @param workerMillisLastTick    CPU time the background threads spent on gas in the last tick, summed over groups
 * @param mainMillisLastTick      time the server thread spent preparing it (grouping, terrain, crafts, geometry): the part
 *                                that is taken from the tick itself
 * @param budgetMillis            the limit set with {@link AerolithApi#setGasBudgetMillis}
 * @param skippedLastTick         how many groups were refused a step for lack of budget
 * @param steamKgPerSecond        steam made by water sprays ({@link AerolithApi#sprayWater}) in the last steps, kg/s
 * @param latentWatts             heat that evaporation took from the gas, W
 * @param waterKgPerSecond        water the sprays put into boxes that had firing nozzles, kg/s
 */
public record GasStats(int nozzles, int groups, double workerMillisLastTick, double mainMillisLastTick, double budgetMillis, int skippedLastTick,
                       double steamKgPerSecond, double latentWatts, double waterKgPerSecond) {}
