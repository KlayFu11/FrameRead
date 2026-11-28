import argparse
import hashlib
import importlib.util
import json
import os
import subprocess
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description="Recheck a completed fresh platform report with a new real follow-up")
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    root = Path('/root/frameread-s12')
    if (os.environ.get('WSL_DISTRO_NAME') != 'FrameRead-S12' or Path.cwd().resolve() != root
            or args.source.resolve().parent != root / 'runtime/s12'
            or args.output.resolve().parent != root / 'runtime/s12'
            or os.environ.get('DOCKER_HOST') != 'unix:///var/run/docker.sock'
            or os.environ.get('DOCKER_CONFIG') != str(root / 'runtime/s12/docker-config')
            or any(os.environ.get(key) for key in ('DOCKER_CONTEXT', 'DOCKER_TLS_VERIFY', 'DOCKER_CERT_PATH'))):
        parser.error('Use dedicated S12 configuration and direct runtime/s12 children')
    os.umask(0o077)
    args.output.mkdir(mode=0o700)
    spec = importlib.util.spec_from_file_location('platform_acceptance', Path(__file__).with_name('platform_acceptance.py'))
    api = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(api)
    previous = json.loads((args.source / 'platform-evidence.json').read_bytes())
    session = json.loads((args.source / 'private-browser-session.json').read_bytes())
    api.require('fresh analysis returned a durable report' in previous['checks']
                and 'analysis performed fresh work without observed report or fixed material reuse' in previous['checks'],
                'Source must contain a completed fresh report; this run does not create fresh materials')
    media = previous['mediaId']
    api.require(media == session['mediaId'] and previous['completionId'] == session['completionId'], 'Source identity mismatch')
    helper = Path(__file__).with_name('InspectMaterials.java').resolve()
    evidence = {'passed': False, 'mediaId': media, 'completionId': session['completionId'],
                'sourceRun': args.source.name,
                'sourceEvidenceSha256': hashlib.sha256((args.source / 'platform-evidence.json').read_bytes()).hexdigest(),
                'revision': subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip(),
                'scriptSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                'boundary': 'one new real follow-up on the original completed fresh report; original failure retained'}
    try:
        token = api.request(args.output, 'login', '/user/login', method='POST',
                            body={key: session[key] for key in ('username', 'password')}, private=True)['token']
        scope = {key: session[key] for key in ('goal', 'mode')}
        scope['id'] = media
        before = api.request(args.output, 'before', '/analysis/analysis-status', token=token, params=scope)
        api.require(before['state'] == 'COMPLETED' and before['completionId'] == session['completionId'], 'Report missing')
        question = 'Quote the first spoken phrase explaining the topic, its time, evidence source and precision.'
        answer = api.request(args.output, 'follow-up', '/analysis/follow-up', token=token, method='POST',
                             params={**scope, 'completionId': session['completionId'], 'question': question}, timeout=250)
        trace = api.request(args.output, 'follow-up-trace', '/analysis/agent-trace', token=token,
                            params={**scope, 'goal': question})
        counters = trace['counters']
        api.require(answer and trace['taskId'] == media and counters.get('modelCalls', 0) > 0
                    and counters.get('asrCalls', 0) == 0 and counters.get('ocrCalls', 0) == 0, 'Follow-up call boundary mismatch')
        after = api.request(args.output, 'reopened', '/analysis/analysis-status', token=token, params=scope)
        api.require(after['completionId'] == before['completionId'] and after['result'] == before['result'], 'Report changed')
        material = api.read_materials(args.output, helper, media, consumers=True)
        original = json.loads((args.source / 'materials.jsonl').read_bytes())
        api.require(material['fingerprint'] == original['fingerprint'], 'Adopted material changed')
        api.require(material['reportUsesTimedSubtitle'] and material['followUpUsesTimedSubtitle'], 'Timed subtitle consumption mismatch')
        evidence.update(passed=True, counters=counters, fingerprint=material['fingerprint'],
                        reportSha256=hashlib.sha256(after['result'].encode()).hexdigest())
    except (AssertionError, KeyError, ValueError, OSError, subprocess.SubprocessError) as error:
        evidence['failureType'] = type(error).__name__
    finally:
        (args.output / 'followup-evidence.json').write_text(json.dumps(evidence, indent=2), encoding='utf-8')
    print(json.dumps(evidence))
    return 0 if evidence['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
