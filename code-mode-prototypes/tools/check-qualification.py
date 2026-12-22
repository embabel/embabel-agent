"""Check fresh prototype Surefire reports. Run after a successful clean test, never instead of Maven."""
import argparse
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


# Floor counts prevent an empty or partially selected suite from satisfying a release gate.
# For optional suites count only executed tests. Local results never qualify the remote lane.
CORE = {
    'ProviderFailureTest': 18, 'CallerDispatchTest': 6, 'CallerDispatchLifecycleTest': 5, 'SandboxPolicyTest': 8,
    'JavaInvocationTest': 5, 'JavaCodeModeTest': 3, 'JavaInvoiceTest': 3, 'JavaProjectionFailureTest': 7,
    'JavaValueSandboxTest': 3, 'ValueReconciliationTest': 7, 'ValueSandboxTest': 3,
    'InventoryBatchTest': 6, 'ServiceDisconnectTest': 2, 'ServiceOptInTest': 5,
    'ReadOnlyHostTest': 3, 'SpringControlSnapshotTest': 1, 'RemoteFramesTest': 8,
    'MethodSecurityIntegrationTest': 3, 'ServiceEvidenceTest': 4,
    'ProgrammingEnvironmentPolicyTest': 17, 'DeclaredScopeTest': 6, 'LanguageAdmissionTest': 4,
    'ServiceScanTest': 6, 'TypedViewTest': 4, 'JavaServiceTest': 4, 'TypeScriptDeclarationsTest': 3,
    'LanguageServiceToolsTest': 2, 'JavaScriptArgumentsTest': 4, 'CodeModePipelineTest': 7,
    'PipelineTransactionTest': 4,
}
# Triage runs once with invocation selectors and once with an Action declaration in each lane.
PAIRED = {
    'CallerActionTest': 1, 'CallerEffectsTest': 1, 'ProxyParityTest': 1,
    'ArgumentSecurityTest': 1, 'ResultSecurityTest': 1, 'WriteAuthorizationTest': 1, 'QueryBeanTest': 5,
    'ShipmentRetryTest': 2, 'TransactionPolicyTest': 7, 'TransactionalRenewalTest': 1,
    'FluentTransactionTest': 2, 'InvestigationTest': 1, 'ScopedInvestigationTest': 2,
    'InventoryTransactionTest': 1, 'SandboxParityTest': 1, 'ServicePolicyParityTest': 1,
}
SCENARIOS = {'SplitPayoutTest': 1, 'TripperTest': 3, 'FulfillmentTest': 4}


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('lane', choices=['local', 'remote', 'live', 'follow-up', 'languages'])
    cli.add_argument('--reports', type=Path, default=Path(__file__).resolve().parents[1] / 'target' / 'surefire-reports')
    args = cli.parse_args()
    required = {**CORE, **PAIRED, **SCENARIOS, 'FollowUpActionTest': 1, 'FollowUpLoopsTest': 1,
                'QueryProgramTest': 1, 'RefundInvestigationTest': 1, 'ServiceIntentTest': 1}
    complete = set(CORE)
    if args.lane in ('remote', 'live'):
        required.update({name: count + 1 for name, count in PAIRED.items()})
        required['ScopedInvestigationTest'] += 1
        required['RemoteProviderTest'] = 4
        complete.update(PAIRED)
        complete.add('RemoteProviderTest')
    if args.lane == 'live':
        required.update({name: count + 1 for name, count in SCENARIOS.items()})
        complete.update(SCENARIOS)
    if args.lane == 'follow-up':
        required = {'FollowUpActionTest': 3, 'FollowUpLoopsTest': 2}
        complete = set(required)

    if args.lane == 'languages':
        required = {'DraftChecksTest': 6, 'LanguageServerSessionTest': 4, 'LispDraftChecksTest': 2,
                    'JavaServiceTest': 4, 'JavaScriptArgumentsTest': 4, 'LanguageServiceToolsTest': 2,
                    'LanguageSpendTest': 3, 'CodeModePipelineTest': 7, 'PipelineTransactionTest': 4}
        # TypeScript and live authoring have independent opt-ins.
        complete = set(required) - {'LanguageSpendTest', 'DraftChecksTest', 'LanguageServerSessionTest'}

    ran = {}
    errors = []
    skipped = 0
    for report in sorted(args.reports.glob('TEST-*.xml')):
        suite = ET.parse(report).getroot()
        name = suite.attrib['name'].split('.')[-1]
        if args.lane in ('follow-up', 'languages') and name not in required:
            continue
        if name in ran:
            errors.append(f'{name} has multiple reports')
        cases = suite.findall('testcase')
        omitted = sum(case.find('skipped') is not None for case in cases)
        skipped += omitted
        ran[name] = len(cases) - omitted
        if len(cases) != int(suite.attrib['tests']) or omitted != int(suite.attrib['skipped']):
            errors.append(f'{name} has inconsistent counts')
        if args.lane == 'languages' and name == 'LanguageSpendTest':
            executed = {case.attrib['name'] for case in cases if case.find('skipped') is None}
            for control in ('faultTargetsTheBoundArgumentOnly', 'literalMinimumFailsBeforeExecution',
                            'dynamicMinimumIsDeniedAtTheHost'):
                if control not in executed:
                    errors.append(f'{name} omitted {control}')
        if name in complete and omitted:
            errors.append(f'{name} skipped {omitted} required tests')
        if any(int(suite.attrib[key]) for key in ('errors', 'failures')) or any(
            event.tag in ('failure', 'error', 'flakyFailure', 'flakyError', 'rerunFailure', 'rerunError')
            for case in cases for event in case
        ):
            errors.append(f'{name} reported a failure, error or rerun')
    for name, minimum in required.items():
        if ran.get(name, 0) < minimum:
            errors.append(f'{name} ran {ran.get(name, 0)} of {minimum} required tests')
    print(f'{args.lane} | {len(ran)} suites | {sum(ran.values())} executed | {skipped} skipped')
    for error in errors:
        print(error, file=sys.stderr)
    return int(bool(errors))


if __name__ == '__main__':
    sys.exit(main())
