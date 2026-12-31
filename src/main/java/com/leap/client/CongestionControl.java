package com.leap.client;

import com.leap.utils.Config;

/** Congestion window policy, in packets. */
abstract class CongestionControl {

    /** What one ACK told the sender. */
    static final class Sample {
        int acked;            // newly delivered packets
        int inFlight;
        long now;             // nanoseconds
        long minRttUs;
        double deliveryRate;  // packets per second, 0 if unknown
        boolean roundStart;   // first ACK of a new round trip
        boolean inRecovery;
    }

    final int maxWindow;
    double cwnd = Config.INITIAL_CWND;

    CongestionControl(int maxWindow) {
        this.maxWindow = maxWindow;
    }

    static CongestionControl create(String name, int maxWindow) {
        switch (name) {
            case "reno":  return new Reno(maxWindow);
            case "cubic": return new Cubic(maxWindow);
            case "bbr":   return new Bbr(maxWindow);
            default:
                throw new IllegalArgumentException("--cc must be reno, cubic or bbr, not " + name);
        }
    }

    double cwnd() {
        return cwnd;
    }

    double ssthresh() {
        return maxWindow;
    }

    abstract void onAck(Sample sample);

    abstract void onLoss();

    abstract void onTimeout();

    /** Packets per second the pacer should allow. */
    abstract double pacingRate(long srttUs);

    /** Slow start doubles per round trip; congestion avoidance adds one. */
    static class Reno extends CongestionControl {
        double ssthresh;

        Reno(int maxWindow) {
            super(maxWindow);
            ssthresh = maxWindow;
        }

        @Override
        double ssthresh() {
            return ssthresh;
        }

        @Override
        void onAck(Sample s) {
            if (s.inRecovery) return;
            cwnd += cwnd < ssthresh ? s.acked : s.acked / cwnd;
            cwnd = Math.min(cwnd, maxWindow);
        }

        @Override
        void onLoss() {
            ssthresh = Math.max(cwnd / 2, Config.MIN_CWND);
            cwnd = ssthresh;
        }

        @Override
        void onTimeout() {
            ssthresh = Math.max(cwnd / 2, Config.MIN_CWND);
            cwnd = Config.MIN_CWND; // never collapse to a single packet
        }

        @Override
        double pacingRate(long srttUs) {
            double gain = cwnd < ssthresh ? 2.0 : 1.25;
            return gain * cwnd * 1e6 / srttUs;
        }
    }

    /** RFC 8312 window growth with beta 0.7, including the Reno-friendly region. */
    static final class Cubic extends Reno {
        private static final double C = 0.4, BETA = 0.7;
        private double wMax;
        private double k;
        private double origin;
        private double renoEstimate;
        private long epochStart;

        Cubic(int maxWindow) {
            super(maxWindow);
        }

        @Override
        void onAck(Sample s) {
            if (s.inRecovery) return;
            if (cwnd < ssthresh) {
                cwnd = Math.min(cwnd + s.acked, maxWindow);
                return;
            }
            if (epochStart == 0) {
                epochStart = s.now;
                origin = Math.max(cwnd, wMax);
                k = Math.cbrt((origin - cwnd) / C);
                renoEstimate = cwnd;
            }
            double t = (s.now - epochStart) / 1e9 + s.minRttUs / 1e6;
            double target = Math.min(origin + C * Math.pow(t - k, 3), 1.5 * cwnd);
            cwnd += target > cwnd ? (target - cwnd) / cwnd * s.acked : s.acked / (100 * cwnd);
            renoEstimate += 3 * (1 - BETA) / (1 + BETA) * s.acked / cwnd;
            cwnd = Math.min(Math.max(cwnd, renoEstimate), maxWindow);
        }

        @Override
        void onLoss() {
            epochStart = 0;
            wMax = cwnd < wMax ? cwnd * (1 + BETA) / 2 : cwnd; // fast convergence
            cwnd = Math.max(cwnd * BETA, Config.MIN_CWND);
            ssthresh = cwnd;
        }

        @Override
        void onTimeout() {
            onLoss();
            cwnd = Config.MIN_CWND;
        }
    }

    /**
     * Simplified BBRv1: paces at the measured bottleneck bandwidth and does not
     * treat random loss as congestion. No PROBE_RTT phase, and the minimum RTT
     * is taken over the whole connection.
     */
    static final class Bbr extends CongestionControl {
        private static final double STARTUP_GAIN = 2.885;
        private static final double[] CYCLE = {1.25, 0.75, 1, 1, 1, 1, 1, 1};
        private static final int FLOOR = 16;
        private static final long ACK_DELAY_US = 2000;

        private enum Mode { STARTUP, DRAIN, PROBE_BW }

        private final double[] bandwidth = new double[10]; // max filter over 10 round trips
        private Mode mode = Mode.STARTUP;
        private int round;
        private double fullBandwidth;
        private int flatRounds;
        private int phase = 2;
        private long phaseStart;

        Bbr(int maxWindow) {
            super(maxWindow);
        }

        private double bottleneck() {
            double max = 0;
            for (double b : bandwidth) max = Math.max(max, b);
            return max;
        }

        @Override
        void onAck(Sample s) {
            if (s.roundStart) {
                round++;
                bandwidth[round % bandwidth.length] = 0;
            }
            int slot = round % bandwidth.length;
            bandwidth[slot] = Math.max(bandwidth[slot], s.deliveryRate);
            double bw = bottleneck();
            double bdp = bw * (s.minRttUs + ACK_DELAY_US) / 1e6;

            if (mode == Mode.STARTUP && s.roundStart) {
                if (bw >= fullBandwidth * 1.25) {
                    fullBandwidth = bw;
                    flatRounds = 0;
                } else if (++flatRounds >= 3) {
                    mode = Mode.DRAIN;
                }
            } else if (mode == Mode.DRAIN && s.inFlight <= bdp) {
                mode = Mode.PROBE_BW;
                phaseStart = s.now;
            } else if (mode == Mode.PROBE_BW
                    && s.now - phaseStart > Math.max(s.minRttUs, 1000) * 1000) {
                phase = (phase + 1) % CYCLE.length;
                phaseStart = s.now;
            }

            if (mode == Mode.STARTUP) {
                cwnd += s.acked;
            } else {
                cwnd = Math.min(cwnd + s.acked, Math.max(2 * bdp, FLOOR));
            }
            cwnd = Math.min(cwnd, maxWindow);
        }

        @Override
        void onLoss() {
            // random loss is not a congestion signal for this model
        }

        @Override
        void onTimeout() {
            cwnd = Config.MIN_CWND;
        }

        @Override
        double pacingRate(long srttUs) {
            double bw = bottleneck();
            if (bw == 0) return STARTUP_GAIN * cwnd * 1e6 / srttUs;
            if (mode == Mode.STARTUP) return STARTUP_GAIN * bw;
            if (mode == Mode.DRAIN) return bw / STARTUP_GAIN;
            return CYCLE[phase] * bw;
        }
    }
}
