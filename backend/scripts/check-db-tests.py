"""Fail CI when required PostgreSQL suites did not execute successfully."""

from pathlib import Path
import xml.etree.ElementTree as ET


REPORTS = Path(__file__).resolve().parents[1] / "build/test-results/test"
REQUIRED = (
    "com.adtune.backend.AdTuneBackendApplicationTests",
    "com.adtune.backend.auth.AuthFlowIntegrationTest",
    "com.adtune.backend.channel.ChannelPromptPublicationIntegrationTest",
    "com.adtune.backend.db.DatabaseMigrationIntegrationTest",
    "com.adtune.backend.db.DbEntitiesIntegrationTest",
    "com.adtune.backend.generation.GenerationFlowIntegrationTest",
    "com.adtune.backend.generation.ChannelRecommendationsIntegrationTest",
    "com.adtune.backend.listing.ListingFlowIntegrationTest",
    "com.adtune.backend.photo.PhotoFlowIntegrationTest",
    "com.adtune.backend.photo.PhotoProcessingRecoveryIntegrationTest",
    "com.adtune.backend.photo.PhotoCorrectionStateIntegrationTest",
    "com.adtune.backend.photo.PhotoCorrectionExecutionIntegrationTest",
    "com.adtune.backend.photo.PhotoCorrectionApplyIntegrationTest",
    "com.adtune.backend.photo.PhotoCorrectionApplyAtomicityIntegrationTest",
    "com.adtune.backend.photo.FileCleanupJobIntegrationTest",
)


def main():
    for name in REQUIRED:
        path = REPORTS / f"TEST-{name}.xml"
        if not path.is_file():
            raise SystemExit(f"Missing PostgreSQL test report: {name}")
        suite = ET.parse(path).getroot()
        cases = suite.findall("testcase")
        if not cases or any(
            case.find(kind) is not None
            for case in cases
            for kind in ("skipped", "failure", "error")
        ):
            raise SystemExit(f"PostgreSQL suite failed, skipped or empty: {name}")
        print(f"{name}: {len(cases)} tests executed successfully")


if __name__ == "__main__":
    main()
