"""AC07.3 on Linux with Python 3, Docker, PG16 Alpine, Git, tar, JDK 17 and Maven.

git fetch origin refs/pull/264/head
python3 order-service/src/test/refund-late/run.py

The two fresh Testcontainers cohorts share only the built artifacts. The guard
uses real RELEASE. S preserves Inventory as reserved and drives worker ticks
explicitly. Its EXPIRED input is historical, never a production transition.
"""
from hashlib import sha256
from pathlib import Path
from subprocess import check_output, run
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET

PAYMENT = 'a562991cbafc8f164f458fc8640db00d52694f66'
RUNNER = '5da831cd64c355b385b2e48cf872e4480c2d3e118c96b9c5087151e38eea3d1f'
HERE = Path(__file__).resolve().parent


def compose(base):
    source = base / 'payment-service/src/test/refund-https/RealRefundB2Tests.java'
    if sha256(source.read_bytes()).hexdigest() != RUNNER:
        raise ValueError('Review the changed B2 runner before adapting the Capture delivery boundary')
    text = source.read_text()
    # Use the same isolated RELEASE opt-in as RealInventoryReleaseIntegrationTests.
    text = text.replace('if (inventory) {\n            if ("reserve-closure"', '''if (inventory) {
            if (Boolean.getBoolean("case.guard")) env.put("INVENTORY_CANONICAL_RELEASE_ENABLED","true");
            if ("reserve-closure"''')
    start = text.index('                    signal("SEND");', text.index('void realRefund('))
    end = text.index('                });', start)
    text = text[:start] + '                    checkCase(order,saga,attempt,owner,inventory,payment);\n' + text[end:]
    text = text[:text.index('    private boolean reclaimedDuplicate(')]
    text = text.replace('private void accept(', 'private HttpRequest evidenceRequest(').replace(
        '        var first = call(post,202);', '''        return post;
    }

    private void accept(JsonNode proof, String token) throws Exception {
        var post = evidenceRequest(proof,token);
        var first = call(post,202);''')
    target = base / 'order-service/src/test/java/com/example/orderworkflow/order/repository' / source.name
    target.write_text(text + (HERE / 'CaseS.java.inc').read_text() + '}\n')
    print('Generated runner', sha256(target.read_bytes()).hexdigest(), flush=True)


def jar(base, service):
    return base / f'{service}-service/target/{service}-service-0.0.1-SNAPSHOT.jar'


def test(base, guard):
    run(['mvn', '-B', '-f', 'order-service/pom.xml', '-Dtest=RealRefundB2Tests',
         '-Dfixture.failed=false', f'-Dcase.guard={guard}',
         f'-Dtest.closure.payment.jar={jar(base,"payment")}',
         f'-Dtest.closure.inventory.jar={jar(base,"inventory")}',
         f'-Drefund.classes={base}/payment-service/target/test-classes', 'test'], cwd=base, check=True)
    report, = (base / 'order-service/target/surefire-reports').glob('TEST-*RealRefundB2Tests.xml')
    suite = ET.parse(report)
    if len(suite.findall('testcase')) != 1 or suite.findall('.//skipped'):
        raise RuntimeError('Expected one executed case')


if __name__ == '__main__':
    head = check_output(['git', 'rev-parse', 'HEAD'], text=True, cwd=HERE).strip()
    for file in (HERE / 'CaseS.java.inc', Path(__file__).resolve()):
        if file.read_bytes() != check_output(['git', 'show', f'{head}:./{file.name}'], cwd=HERE):
            raise ValueError(f'{file.name} differs from HEAD')
    print('Order/Inventory', head, 'Payment', PAYMENT, flush=True)
    with TemporaryDirectory() as directory:
        root = Path(directory)
        for ref, paths in [(head, ['pom.xml', 'order-service', 'inventory-service', 'notification-service']),
                           (PAYMENT, ['payment-service'])]:
            archive = root / 'sources.tar'
            run(['git', 'archive', '-o', archive, ref, *paths], cwd=HERE.parents[3], check=True)
            run(['tar', 'xf', archive], cwd=root, check=True)
        compose(root)
        run(['mvn', '-B', '-pl', 'inventory-service,payment-service', '-am', '-DskipTests', 'package'],
            cwd=root, check=True)
        for name in ('inventory', 'payment'):
            print(name, sha256(jar(root, name).read_bytes()).hexdigest(), flush=True)
        for control in ('true', 'false'):
            test(root, control)
