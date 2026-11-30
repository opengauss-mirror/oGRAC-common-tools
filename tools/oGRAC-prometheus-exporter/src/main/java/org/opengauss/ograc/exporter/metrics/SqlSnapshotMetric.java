package org.opengauss.ograc.exporter.metrics;

import io.prometheus.client.Collector;
import io.prometheus.client.Gauge;
import java.util.ArrayList;
import java.util.List;

/** Exposes database-owned absolute values; never increments them on each scrape. */
final class SqlSnapshotMetric extends Collector implements Collector.Describable {
  private final Gauge snapshot;
  private final boolean counter;
  private final String name;
  private final String help;
  private final int nameLabelIndex;
  private final java.util.Set<String> counterRows;
  private volatile boolean invalidUnlabelled;

  SqlSnapshotMetric(String name, String help, String[] labels, boolean counter,
      java.util.Set<String> counterRows) {
    this.name = name;
    this.help = help;
    this.counter = counter;
    this.counterRows = counterRows;
    this.nameLabelIndex = java.util.Arrays.asList(labels).indexOf("NAME");
    snapshot = Gauge.build().name(name).help(help).labelNames(labels).create();
  }

  void set(double value) {
    if (invalid(value, counter)) {
      invalidUnlabelled = true;
      snapshot.clear();
      throw new InvalidSampleException();
    }
    snapshot.set(value);
    invalidUnlabelled = false;
  }

  Child labels(String... values) {
    Gauge.Child child = snapshot.labels(values);
    boolean isCounter = counter || (nameLabelIndex >= 0
        && counterRows.contains(values[nameLabelIndex]));
    return new Child(child, isCounter, values.clone());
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
    private final Gauge.Child delegate;
    private final boolean counter;
    private final String[] labelValues;
    Child(Gauge.Child delegate, boolean counter, String[] labelValues) {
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
    }
  }

  public List<MetricFamilySamples> collect() {
    // Gauge.clear() recreates an unlabelled zero; do not expose it as a database reset.
    if (invalidUnlabelled) {
      return java.util.Collections.singletonList(new MetricFamilySamples(name, Type.COUNTER,
          help, java.util.Collections.emptyList()));
    }
    if (!counter && counterRows.isEmpty()) { return snapshot.collect(); }
    List<MetricFamilySamples.Sample> samples = new ArrayList<>();
    List<MetricFamilySamples.Sample> gauges = new ArrayList<>();
    String counterName = counter ? name : name + "_counter";
    for (MetricFamilySamples family : snapshot.collect()) {
      for (MetricFamilySamples.Sample sample : family.samples) {
        int index = sample.labelNames.indexOf("NAME");
        if (counter || (index >= 0 && counterRows.contains(sample.labelValues.get(index)))) {
          samples.add(new MetricFamilySamples.Sample(counterName + "_total",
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
