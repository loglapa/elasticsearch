/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */
package org.elasticsearch.compute.aggregation;

import org.elasticsearch.compute.data.Block;
import org.elasticsearch.compute.operator.DriverContext;

/**
 * Maintains centered moments for DERIV. Centered partials include the origins of both means.
 * The plan selects one representation for all participants in a query.
 */
public class SimpleLinearRegressionWithTimeseries implements AggregatorState {
    @Override
    public void toIntermediate(Block[] blocks, int offset, DriverContext driverContext) {
        blocks[offset + 0] = driverContext.blockFactory().newConstantLongBlockWith(count, 1);
        blocks[offset + 1] = driverContext.blockFactory().newConstantDoubleBlockWith(sumVal, 1);
        blocks[offset + 2] = driverContext.blockFactory().newConstantDoubleBlockWith(sumTs, 1);
        blocks[offset + 3] = driverContext.blockFactory().newConstantDoubleBlockWith(sumTsVal, 1);
        blocks[offset + 4] = driverContext.blockFactory().newConstantDoubleBlockWith(sumTsSq, 1);
        if (centered) {
            blocks[offset + 5] = driverContext.blockFactory().newConstantLongBlockWith(origin, 1);
            blocks[offset + 6] = driverContext.blockFactory().newConstantDoubleBlockWith(valueOrigin, 1);
        }
    }

    @Override
    public void close() {

    }

    long count;
    long origin;
    double valueOrigin;
    private double timeError;
    private double valueError;
    // In centered mode these slots hold the two mean offsets, the cross deviation and the timestamp squared deviation.
    double sumVal;
    double sumTs;
    double sumTsVal;
    double sumTsSq;
    private final double dateFactor;
    private final boolean centered;

    SimpleLinearRegressionWithTimeseries(boolean dateNanos, boolean centered) {
        this.dateFactor = dateNanos ? 1_000_000.0 : 1.0;
        this.centered = centered;
    }

    void add(long ts, double val) {
        if (centered == false) {
            double time = ts / dateFactor;
            merge(1, val, time, time * val, time * time, 0, 0);
        } else if (count == 0) {
            origin = ts;
            valueOrigin = val;
            count = 1;
        } else {
            // Welford update in native timestamp units, with one reciprocal for both means.
            double dt = offset(ts) - sumTs;
            double dv = (val - valueOrigin) - sumVal;
            double weight = 1.0 / ++count;
            double correction = dt * (1.0 - weight);
            sumTsVal += correction * dv;
            sumTsSq += correction * dt;
            updateMeans(dt * weight, dv * weight);
        }
    }

    private double offset(long timestamp) {
        // Subtract before conversion to preserve adjacent nanoseconds. Fall back for spans exceeding Long.MAX_VALUE.
        long difference = timestamp - origin;
        return ((timestamp ^ origin) & (timestamp ^ difference)) < 0 ? (double) timestamp - origin : difference;
    }

    private void updateMeans(double dt, double dv) {
        // Kahan compensation retains small increments as the sample count grows.
        dt -= timeError;
        double time = sumTs + dt;
        timeError = (time - sumTs) - dt;
        sumTs = time;
        dv -= valueError;
        double value = sumVal + dv;
        valueError = (value - sumVal) - dv;
        sumVal = value;
    }

    void merge(long n, double value, double time, double cross, double square, long otherOrigin, double otherValueOrigin) {
        if (n == 0) {
            return;
        }
        if (centered && count > 0) {
            // Chan's parallel update after translating the other means to our origins.
            double weight = (double) n / (count + n);
            double dt = offset(otherOrigin) + (time - sumTs);
            double dv = (otherValueOrigin - valueOrigin) + (value - sumVal);
            double correction = dt * (count * weight);
            sumTsVal += cross + correction * dv;
            sumTsSq += square + correction * dt;
            updateMeans(weight * dt, weight * dv);
        } else {
            origin = otherOrigin;
            valueOrigin = otherValueOrigin;
            sumVal += value;
            sumTs += time;
            sumTsVal += cross;
            sumTsSq += square;
        }
        count += n;
    }

    /** Returns the change per second, or NaN when the timestamps have no variance. */
    public double slope() {
        if (count <= 1) {
            return Double.NaN;
        }
        double numerator = centered ? sumTsVal : count * sumTsVal - sumTs * sumVal;
        double denominator = centered ? sumTsSq : count * sumTsSq - sumTs * sumTs;
        if (denominator == 0) {
            return Double.NaN;
        }
        return numerator / denominator * (centered ? dateFactor * 1000.0 : 1000.0);
    }

    public double intercept() {
        if (count == 0) {
            return 0.0;
        }
        if (centered) {
            return valueOrigin + sumVal - slope() * ((origin + sumTs) / (dateFactor * 1000.0));
        }
        return (sumVal - slope() * (sumTs / 1000.0)) / count;
    }
}
