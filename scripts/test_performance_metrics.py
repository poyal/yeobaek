import unittest
import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from performance_metrics import benchmark_outputs, distribution, frame_distribution, regression

spec = importlib.util.spec_from_file_location('compare_performance', Path(__file__).with_name('compare-performance.py'))
compare = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compare)


class PerformanceMetricsTest(unittest.TestCase):
    def test_benchmark_evidence_depends_on_measurement_type(self):
        for name in ('listThousandFiles', 'imageSeekAndTextLayout', 'seekAndSearchThreeFormats'):
            self.assertEqual((False, True), benchmark_outputs('formats-macro', 36, name))
        for name in (None, 'cachedOpenFourFormats'):
            self.assertEqual((True, True), benchmark_outputs('formats-macro', 36, name))
        self.assertEqual((True, False), benchmark_outputs('formats-macro', 36, 'scrollImages'))
        self.assertEqual((True, False), benchmark_outputs('history-macro', 36))
        self.assertEqual((True, False), benchmark_outputs('macro', 30))
        self.assertEqual((True, False), benchmark_outputs('profile', 36))

    def test_one_bad_frame_cannot_hide_behind_percentiles(self):
        rows = [[-1] * 100 for _ in range(10)]
        rows[6][-1] = 125
        result = frame_distribution(rows, deadline=True)
        self.assertTrue(result['eligible'])
        self.assertEqual((-1, 125, 7), (result['p99'], result['maximum'], result['worst_iteration']))
        self.assertEqual(1, result['iterations_with_misses'])
        self.assertEqual(1, result['over_100ms_count'])
        self.assertEqual(.1, result['over_deadline_percent'])

    def test_missing_rounds_and_cpu_duration_are_not_deadline_results(self):
        self.assertFalse(frame_distribution([[1]] * 9 + [[]], deadline=True)['eligible'])
        self.assertNotIn('over_deadline_count', frame_distribution([[99]] * 10, deadline=False))
        with self.assertRaises(ValueError):
            frame_distribution([[]], deadline=True)

    def test_small_sample_is_not_published_as_percentiles(self):
        row = distribution([2, 1, 3])
        self.assertFalse(row['eligible']); self.assertNotIn('p95', row)
        self.assertEqual([1, 2, 3], row['individual_samples'])

    def test_interpolation_and_invalid_measurements(self):
        self.assertAlmostEqual(28.5, distribution(list(range(31)))['p95'])
        for values in ([], [float('nan')], [float('inf')]):
            with self.assertRaises(ValueError): distribution(values)

    def test_latency_requires_both_relative_and_absolute_regression(self):
        def row(n): return distribution([n] * 30)
        self.assertFalse(regression('open', row(100), row(130)))
        self.assertFalse(regression('open', row(1000), row(1100)))
        self.assertTrue(regression('open', row(1000), row(1200)))

    def test_history_saves_use_small_absolute_and_relative_limits(self):
        def row(ms): return distribution([ms] * 30)
        name = 'historySave/HistoryPositionSumMs'
        self.assertTrue(regression(name, row(20), row(21)))
        self.assertFalse(regression(name, row(2), row(2.9)))
        self.assertFalse(regression(name, row(50), row(52)))
        metrics = compare.required_metrics('history-macro', 36)
        self.assertIn(name, metrics)
        self.assertIn('historyTab/HistoryTabSumMs', metrics)
        self.assertIn('historySave/HistoryPositionPerWriteMs', metrics)
        self.assertEqual(len(metrics), 7)

    def test_history_requires_fast_first_row_even_against_a_slow_baseline(self):
        def row(ms): return distribution([ms] * 30)
        for method, limit in [('historyTab', 100), ('historyRestart', 200)]:
            metric = method + '/HistoryTabSumMs'
            self.assertTrue(compare.compare_metric(metric, row(500), row(limit))['target_met'])
            self.assertEqual('RECHECK', compare.compare_metric(metric, row(500), row(limit + 1))['status'])
            short = compare.compare_metric(metric, row(500), distribution([2] * 29))
            self.assertEqual('NOT_COMPARABLE', short['status'])
            self.assertNotIn('target_met', short)

    def test_frame_deadline_percentage_is_a_separate_trigger(self):
        a = dict(distribution([0] * 30), over_deadline_percent=2)
        b = dict(distribution([1] * 30), over_deadline_percent=4)
        self.assertTrue(regression('frameOverrunMs', a, b))
        self.assertTrue(regression('frameDurationCpuMs', distribution([1] * 30), distribution([3] * 30)))

    def report(self, root, method=None, api=36, case=None):
        (root / 'manifest.json').write_text(json.dumps(dict(suite='formats-macro', api=str(api), method=method)))
        (root / 'summary.json').write_text(json.dumps(dict(status='PASS')))
        (root / 'benchmark').mkdir(exist_ok=True)
        (root / 'benchmark/result-benchmarkData.json').write_text(json.dumps(dict(benchmarks=[case or dict(
            name='coldProcessStartup', metrics=dict(timeToInitialDisplayMs=dict(runs=[200] * 30)))])))

    def test_pass_summary_cannot_hide_missing_suite_measurements(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            self.report(root)
            with self.assertRaisesRegex(ValueError, 'Incomplete measurements'):
                compare.read_run(root)

    def test_per_visit_and_per_write_times_are_separate(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            metrics = {}
            for label in ('Position', 'Activate', 'Return', 'FinalFlush'):
                metrics['History' + label + 'SumMs'] = dict(runs=[9] * 30)
                metrics['History' + label + 'Count'] = dict(runs=[3 if label == 'Position' else 1] * 30)
            self.report(root, method='historySave', case=dict(name='historySave', metrics=metrics))
            (root / 'manifest.json').write_text(json.dumps(dict(suite='history-macro', api='36', method='historySave')))
            result = compare.read_run(root)[1]
            self.assertEqual(3, result['historySave/HistoryPositionPerWriteMs']['p95'])
            self.assertEqual(9, result['historySave/HistoryPositionSumMs']['p95'])

    def test_zero_recorded_sections_are_not_zero_latency(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            case = dict(name='historyTab', metrics=dict(HistoryTabSumMs=dict(runs=[5] * 30),
                                                         HistoryTabCount=dict(runs=[1] * 29 + [0])))
            self.report(root, method='historyTab', case=case)
            (root / 'manifest.json').write_text(json.dumps(dict(suite='history-macro', api='36', method='historyTab')))
            with self.assertRaisesRegex(ValueError, 'Missing trace sections'):
                compare.read_run(root)

    def test_selected_method_requires_its_measurements_and_respects_api(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            self.report(root, method='coldProcessStartup')
            self.assertEqual({'coldProcessStartup/timeToInitialDisplayMs'}, set(compare.read_run(root)[1]))
            self.report(root, method='scrollPdf')
            with self.assertRaisesRegex(ValueError, 'Incomplete measurements'):
                compare.read_run(root)
            for api in (30, 36):
                with self.subTest(api=api):
                    frame = dict(name='scrollPdf', sampledMetrics=dict(frameDurationCpuMs=dict(runs=[[10, 11]] * 10)))
                    self.report(root, method='scrollPdf', api=api, case=frame)
                    if api == 30:
                        self.assertEqual({'scrollPdf/frameDurationCpuMs'}, set(compare.read_run(root)[1]))
                    else:
                        with self.assertRaisesRegex(ValueError, 'frameOverrunMs'):
                            compare.read_run(root)
                        frame['sampledMetrics']['frameOverrunMs'] = dict(runs=[[-1, 2]] * 10)
                        self.report(root, method='scrollPdf', api=api, case=frame)
                        self.assertEqual(2, len(compare.read_run(root)[1]))


if __name__ == '__main__': unittest.main()
