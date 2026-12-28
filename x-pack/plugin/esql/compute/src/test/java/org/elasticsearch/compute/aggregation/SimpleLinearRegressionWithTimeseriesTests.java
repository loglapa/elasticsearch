/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.compute.aggregation;

import org.elasticsearch.test.ESTestCase;

import java.time.Instant;

/** Regression coverage for short DERIV buckets at modern epoch timestamps. */
public class SimpleLinearRegressionWithTimeseriesTests extends ESTestCase {
    private static final long START = Instant.parse("2024-05-10T00:00:00Z").toEpochMilli();

    /** The gauge is seconds since midnight, sampled in descending timestamp order. */
    public void testLinearGaugePerMinute() {
        for (boolean nanos : new boolean[] { false, true }) {
            assertEquals(1.0, bucket(nanos, 35, 5).slope(), 1e-12);
            assertEquals(1.0, bucket(nanos, 95, 65).slope(), 1e-12);
            assertEquals(1.0, bucket(nanos, 160, 140, 120).slope(), 1e-12);
            assertEquals(1.0, bucket(nanos, 230, 220, 210, 200, 190, 180).slope(), 1e-12);
        }
    }

    /** Unequal partitions need both the within-partition and between-partition deviations. */
    public void testMergePartialStates() {
        for (boolean reverse : new boolean[] { false, true }) {
            var first = bucket(false, 230, 220);
            var second = bucket(false, 210, 200, 190, 180);
            var result = bucket(false);
            merge(result, reverse ? second : first);
            merge(result, bucket(false));
            merge(result, reverse ? first : second);
            assertEquals(1.0, result.slope(), 1e-12);
        }
    }

    /** Singleton reductions must retain the low bits of epoch nanos on both sides of the merge. */
    public void testAdjacentNanoseconds() {
        var state = irregular(1);
        merge(state, irregular(2));
        assertEquals(2e9, state.slope(), 1e-6);
        assertEquals(2e9, irregular(2, 1).slope(), 1e-6);
    }

    /** Irregular spacing produces fractional means even for integer observations. */
    public void testIrregularNanosecondPartitions() {
        var left = irregular(101, 42, 17);
        var middle = irregular(11, 5, 3);
        var right = irregular(1, 0);
        merge(left, middle);
        merge(left, right);
        merge(right, middle);
        merge(right, irregular(101, 42, 17));
        // Mean time is 22.5 ns and squared deviations sum to 8360. The outlier adds -22.5 * 8 to the covariance sum.
        double expected = (2.0 - 180.0 / 8360.0) * 1e9;
        assertEquals(expected, left.slope(), 1e-5);
        assertEquals(expected, right.slope(), 1e-5);
        assertEquals(expected, irregular(101, 42, 17, 11, 5, 3, 1, 0).slope(), 1e-5);
    }

    private static SimpleLinearRegressionWithTimeseries irregular(int... offsets) {
        var state = new SimpleLinearRegressionWithTimeseries(true, true);
        for (int offset : offsets) {
            state.add(START * 1_000_000L + offset, 1e15 + (offset == 0 ? 8 : 2 * offset));
        }
        return state;
    }

    /** A flat partial and a singleton still contribute to the overall slope. */
    public void testBetweenPartitionDeviation() {
        var state = new SimpleLinearRegressionWithTimeseries(false, true);
        state.add(START, 3);
        state.add(START + 1000, 3);
        var last = new SimpleLinearRegressionWithTimeseries(false, true);
        last.add(START + 2000, 7);
        merge(state, last);
        assertEquals(2.0, state.slope(), 1e-12);
    }

    /** Older reducers expect the original raw power sums in milliseconds. */
    public void testLegacyPartial() {
        var state = new SimpleLinearRegressionWithTimeseries(false, false);
        state.add(1000, 2);
        state.add(3000, 5);
        assertEquals(2, state.count);
        assertEquals(7, state.sumVal, 0);
        assertEquals(4000, state.sumTs, 0);
        assertEquals(17000, state.sumTsVal, 0);
        assertEquals(10000000, state.sumTsSq, 0);
        assertEquals(1.5, state.slope(), 1e-12);
    }

    /** Neither a singleton nor repeated timestamps define a slope. */
    public void testNoTimeVariation() {
        var state = bucket(false, 5);
        assertTrue(Double.isNaN(state.slope()));
        state.add(START + 5000, 10);
        assertTrue(Double.isNaN(state.slope()));
    }

    private static SimpleLinearRegressionWithTimeseries bucket(boolean nanos, int... seconds) {
        var state = new SimpleLinearRegressionWithTimeseries(nanos, true);
        for (int second : seconds) {
            state.add((START + second * 1000L) * (nanos ? 1_000_000L : 1L), second);
        }
        return state;
    }

    private static void merge(SimpleLinearRegressionWithTimeseries state, SimpleLinearRegressionWithTimeseries part) {
        DerivDoubleAggregator.combineIntermediate(
            state,
            part.count,
            part.sumVal,
            part.sumTs,
            part.sumTsVal,
            part.sumTsSq,
            part.origin,
            part.valueOrigin
        );
    }
}
