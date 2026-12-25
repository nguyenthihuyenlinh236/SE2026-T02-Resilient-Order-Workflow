"""Run after mvn -B -pl inventory-service,payment-service -am clean package. Requires Docker and PR #259 locally."""
from pathlib import Path
from shutil import copyfile, which
from subprocess import run
from tempfile import TemporaryDirectory
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
ORDER = "c9b90e73bd835b2e22e8d4639d972ac557ef5138"


def jar(module):
    result, = (ROOT / module / "target").glob("*-SNAPSHOT.jar")
    return result


with TemporaryDirectory() as directory:
    base = Path(directory)
    archive = base / "order.zip"
    run(["git", "archive", "--format=zip", "-o", archive, ORDER, "pom.xml", "order-service"],
        cwd=ROOT, check=True)
    with ZipFile(archive) as files:
        files.extractall(base)
    order = base / "order-service"
    package = order / "src/test/java/com/example/orderworkflow/order/repository"
    copyfile(HERE / "RealRefundB2Tests.java", package / "RealRefundB2Tests.java")
    for failed in ("false", "true"):
        run([which("mvn"), "-B", "-f", order / "pom.xml", "-Dtest=RealRefundB2Tests",
             f"-Dfixture.failed={failed}", f"-Dtest.closure.payment.jar={jar('payment-service')}",
             f"-Dtest.closure.inventory.jar={jar('inventory-service')}",
             f"-Drefund.classes={ROOT / 'payment-service/target/test-classes'}", "test"],
            cwd=base, check=True)
