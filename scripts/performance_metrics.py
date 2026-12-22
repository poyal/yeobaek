"""Small pure analysis functions; no device access or I/O on import."""
import math

HISTORY_P95_MS = {
    'historyTab/HistoryTabSumMs': 100,
    'historyRestart/HistoryTabSumMs': 200,
}


def required_metrics(suite, api, method=None):
    """Expected observations, including API-dependent frame metrics."""
    frame_names = ['frameDurationCpuMs'] + (['frameOverrunMs'] if int(api) >= 31 else [])
    if suite == 'macro':
        cases = {name: [f'{name}/{metric}' for metric in frame_names]
                 for name in ('scroll10MiB', 'scroll50MiB', 'scrollLongParagraph', 'scrollManyEmptyLines')}
        cases.update({name: [f'{name}/OpenTextSumMs']
                      for name in ('warmOpen10MiB', 'warmOpen10MiBWithoutProfile')})
    elif suite == 'history-macro':
        cases = {
            'historyTab': ['historyTab/HistoryTabSumMs'],
            'historyRestart': ['historyRestart/HistoryTabSumMs'],
            'historySave': ['historySave/HistoryPositionPerWriteMs'] + ['historySave/History' + part + 'SumMs'
                            for part in ('Activate', 'Position', 'FinalFlush', 'Return')],
        }
    elif suite == 'formats-macro':
        cases = {name: [f'{name}/{metric}' for metric in frame_names]
                 for name in ('cachedOpenFourFormats', 'scrollText', 'scrollPdf', 'scrollImages', 'scrollEpub')}
        cases['coldProcessStartup'] = ['coldProcessStartup/timeToInitialDisplayMs']
        cases['cachedOpenFourFormats'] += ['ui/cached_open_' + kind for kind in ('reader', 'pdf', 'image', 'epub')]
        cases['seekAndSearchThreeFormats'] = ['ui/' + action + '_' + kind
                                             for kind in ('reader', 'pdf', 'epub') for action in ('navigate', 'search')]
        cases['imageSeekAndTextLayout'] = ['ui/navigate_image', 'ui/txt_font_change_until_reader_ready']
        cases['listThousandFiles'] = ['ui/list_1000_files']
    else:
        raise ValueError(f'Unsupported benchmark suite: {suite}')
    if method:
        if method not in cases:
            raise ValueError(f'Unknown benchmark method: {suite}/{method}')
        return set(cases[method])
    return {metric for values in cases.values() for metric in values}


def benchmark_outputs(suite, api, method=None):
    """Only measureRepeated produces files in Android/media. UI timers use app files."""
    if suite == 'profile':
        return True, False
    metrics = required_metrics(suite, api, method)
    ui = {key for key in metrics if key.startswith('ui/')}
    return bool(metrics - ui), bool(ui)


def distribution(values, minimum=30):
    if not values or any(not math.isfinite(value) for value in values):
        raise ValueError('Missing or non-finite measurements')
    values = sorted(values)
    result = dict(samples=len(values), minimum=values[0], maximum=values[-1], eligible=len(values) >= minimum)
    if not result['eligible']:
        result['individual_samples'] = values
        return result
    for label, q in [('p50', .5), ('p95', .95), ('p99', .99)]:
        at = (len(values) - 1) * q; lo = int(at)
        result[label] = values[lo] + (values[min(lo + 1, len(values) - 1)] - values[lo]) * (at - lo)
    return result


def frame_distribution(runs, deadline):
    """Frame quantiles are pooled, but preserve rare misses in individual rounds."""
    pooled = [sample for run in runs for sample in run]
    result = distribution(pooled, minimum=1)
    result.update(iterations=len(runs), eligible=len(runs) >= 10 and all(runs))
    if deadline:
        missed = [sum(ms > 0 for ms in run) for run in runs]
        result.update(over_deadline_percent=sum(missed) / len(pooled) * 100,
                      over_deadline_count=sum(missed),
                      over_50ms_count=sum(ms >= 50 for ms in pooled),
                      over_100ms_count=sum(ms >= 100 for ms in pooled),
                      worst_iteration=1 + next(i for i, run in enumerate(runs) if result['maximum'] in run),
                      iterations_with_misses=sum(count > 0 for count in missed))
    return result


def regression(name, before, after):
    if not before['eligible'] or not after['eligible']:
        raise ValueError('Insufficient samples')
    if 'frame' in name.lower():
        return after['p95'] - before['p95'] >= 2 or (
            'over_deadline_percent' in before and after['over_deadline_percent'] - before['over_deadline_percent'] >= 2)
    delta = after['p95'] - before['p95']
    if name.startswith('historySave/') and name != 'historySave/HistoryReturnSumMs':
        return delta >= 1 and after['p95'] >= before['p95'] * 1.05
    return delta >= 50 and after['p95'] >= before['p95'] * 1.2
