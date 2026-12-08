package org.opengauss.ograc.exporter.metrics;

import io.prometheus.client.Collector;
import io.prometheus.client.Gauge;
import java.util.ArrayList;
import java.util.List;

/** Exposes database-owned absolute values; never increments them on each scrape. */
final class SqlSnapshotMetric extends Collector implements Collector.Describable {
  private volatile Snapshot published;
  private Snapshot replacement;
  private final String[] labelNames;
  private static final class Snapshot {
    final Gauge gauge;
    volatile boolean absent;
    Snapshot(Gauge gauge, boolean absent) { this.gauge = gauge; this.absent = absent; }
  }
  private final boolean counter;
  private final String name;
  private final String help;
  private final String counterSampleName;
  private final int nameLabelIndex;
  private final java.util.Set<String> counterRows;

  SqlSnapshotMetric(String name, String help, String[] labels, boolean counter,
      java.util.Set<String> counterRows) {
    this.name = name;
    this.help = help;
    // MetricFamilySamples normalizes a trailing _total on COUNTER families.
    // Derive the sample name from that same normalization used by describe().
    String counterFamily = counter ? name : name + "_counter";
    String normalizedCounterFamily = new MetricFamilySamples(counterFamily, Type.COUNTER,
        help, new ArrayList<>()).name;
    if (normalizedCounterFamily.isEmpty()) {
      throw new IllegalArgumentException("Counter metric family name must not be empty");
    }
    this.counterSampleName = normalizedCounterFamily + "_total";
    this.counter = counter;
    this.counterRows = counterRows;
    this.nameLabelIndex = java.util.Arrays.asList(labels).indexOf("NAME");
    labelNames = labels.clone();
    published = new Snapshot(newGauge(), true);
  }

  private Gauge newGauge() {
    return Gauge.build().name(name).help(help).labelNames(labelNames).create();
  }

  void beginReplacement() {
    replacement = new Snapshot(newGauge(), labelNames.length == 0);
  }

  void commitReplacement() { published = replacement; replacement = null; }
  void discardReplacement() { replacement = null; }
  private Snapshot writable() { return replacement == null ? published : replacement; }

  void set(double value) {
    Snapshot target = writable();
    if (invalid(value, counter)) {
      target.absent = true;
      target.gauge.clear();
      throw new InvalidSampleException();
    }
    target.gauge.set(value);
    target.absent = false;
  }

  Child labels(String... values) {
    Gauge snapshot = writable().gauge;
    Snapshot target = writable();
    Gauge.Child child = snapshot.labels(values);
    boolean isCounter = counter || (nameLabelIndex >= 0
        && counterRows.contains(values[nameLabelIndex]));
    return new Child(target, snapshot, child, isCounter, values.clone());
  }

  private static boolean invalid(double value, boolean isCounter) {
    return isCounter && (value < 0 || !Double.isFinite(value));
  }

  static final class InvalidSampleException extends IllegalArgumentException {
    InvalidSampleException() {
      super("Database counter must be finite and nonnegative");
    }
  }

  final class Child {
    private final Snapshot target;
    private final Gauge snapshot;
    private final Gauge.Child delegate;
    private final boolean counter;
    private final String[] labelValues;
    Child(Snapshot target, Gauge snapshot, Gauge.Child delegate, boolean counter, String[] labelValues) {
      this.target = target;
      this.snapshot = snapshot;
      this.delegate = delegate;
      this.counter = counter;
      this.labelValues = labelValues;
    }
    void set(double value) {
      if (invalid(value, counter)) {
        snapshot.remove(labelValues);
        throw new InvalidSampleException();
      }
      delegate.set(value);
      target.absent = false;
    }
  }

  public List<MetricFamilySamples> collect() {
    Snapshot current = published;
    Gauge snapshot = current.gauge;
    // Gauge.clear() recreates an unlabelled zero; do not expose it as a database reset.
    if (current.absent) return describe();
    if (!counter && counterRows.isEmpty()) { return snapshot.collect(); }
    List<MetricFamilySamples.Sample> samples = new ArrayList<>();
    List<MetricFamilySamples.Sample> gauges = new ArrayList<>();
    String counterName = counter ? name : name + "_counter";
    for (MetricFamilySamples family : snapshot.collect()) {
      for (MetricFamilySamples.Sample sample : family.samples) {
        int index = sample.labelNames.indexOf("NAME");
        if (counter || (index >= 0 && counterRows.contains(sample.labelValues.get(index)))) {
          samples.add(new MetricFamilySamples.Sample(counterSampleName,
              sample.labelNames, sample.labelValues, sample.value));
        }
        if (!counter) {
          gauges.add(sample);
        }
      }
    }
    List<MetricFamilySamples> result = new ArrayList<>();
    if (!counter) { result.add(new MetricFamilySamples(name, Type.GAUGE, help, gauges)); }
    result.add(new MetricFamilySamples(counterName, Type.COUNTER, help, samples));
    return result;
  }

  public List<MetricFamilySamples> describe() {
    List<MetricFamilySamples> result = new ArrayList<>();
    result.add(new MetricFamilySamples(name, counter ? Type.COUNTER : Type.GAUGE,
        help, new ArrayList<>()));
    if (!counterRows.isEmpty() && !counter) {
      result.add(new MetricFamilySamples(name + "_counter", Type.COUNTER, help, new ArrayList<>()));
    }
    return result;
  }
}
