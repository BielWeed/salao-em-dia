from datetime import datetime
import json
import re
import unittest
import uuid
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
REVIEW_DEVICE_ID = "7f4c9a2e-3b1d-4e85-9c6a-2d8f1b4e7a39"
UUID_RE = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
RFC3339_RE = re.compile(
    r"^(\d{4}-\d{2}-\d{2})[Tt](\d{2}:\d{2}:\d{2})(?:\.(\d+))?([Zz]|[+-]\d{2}:\d{2})$"
)


class SchemaValidationError(ValueError):
    pass


def _matches_type(value, expected_type):
    if expected_type == "object":
        return isinstance(value, dict)
    if expected_type == "string":
        return isinstance(value, str)
    if expected_type == "null":
        return value is None
    if expected_type == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if expected_type == "boolean":
        return isinstance(value, bool)
    if expected_type == "array":
        return isinstance(value, list)
    raise NotImplementedError(f"Unsupported schema type: {expected_type!r}")


def _exact_equal(left, right):
    return type(left) is type(right) and left == right


def _normalize_rfc3339_iso(value):
    match = RFC3339_RE.fullmatch(value)
    if match is None:
        return None
    date_part, time_part, frac_part, tz_part = match.groups()
    if tz_part in ("Z", "z"):
        tz = "+00:00"
    else:
        tz_hours = int(tz_part[1:3])
        tz_minutes = int(tz_part[4:6])
        if not (0 <= tz_hours <= 23 and 0 <= tz_minutes <= 59):
            return None
        tz = tz_part
    # Python 3.10 datetime.fromisoformat() only accepts 0, 3, or 6 fractional digits and no trailing Z.
    frac = f".{frac_part[:6].ljust(6, '0')}" if frac_part is not None else ""
    return f"{date_part}T{time_part}{frac}{tz}"


def _validate_format(value, fmt):
    if not isinstance(value, str):
        return
    if fmt == "uuid":
        if not UUID_RE.fullmatch(value):
            raise SchemaValidationError(f"Invalid uuid format: {value!r}")
        try:
            uuid.UUID(value)
        except ValueError as exc:
            raise SchemaValidationError(f"Invalid uuid value: {value!r}") from exc
    elif fmt == "date-time":
        iso = _normalize_rfc3339_iso(value)
        if iso is None:
            raise SchemaValidationError(f"Invalid date-time format: {value!r}")
        try:
            datetime.fromisoformat(iso)
        except ValueError as exc:
            raise SchemaValidationError(f"Invalid date-time value: {value!r}") from exc
    else:
        raise NotImplementedError(f"Unsupported schema format: {fmt!r}")


def validate_against_schema(instance, schema, path="$"):
    if "type" in schema:
        allowed = schema["type"]
        allowed_types = [allowed] if isinstance(allowed, str) else list(allowed)
        if not any(_matches_type(instance, item) for item in allowed_types):
            raise SchemaValidationError(
                f"{path}: expected type {allowed_types!r}, got {type(instance).__name__}"
            )

    if "const" in schema and not _exact_equal(instance, schema["const"]):
        raise SchemaValidationError(f"{path}: expected const {schema['const']!r}, got {instance!r}")

    if "enum" in schema and not any(_exact_equal(instance, item) for item in schema["enum"]):
        raise SchemaValidationError(f"{path}: value {instance!r} not in enum {schema['enum']!r}")

    if "format" in schema:
        _validate_format(instance, schema["format"])

    if isinstance(instance, dict):
        props = schema.get("properties", {})
        for req in schema.get("required", []):
            if req not in instance:
                raise SchemaValidationError(f"{path}: missing required property {req!r}")
        if schema.get("additionalProperties") is False:
            extras = set(instance.keys()) - set(props.keys())
            if extras:
                raise SchemaValidationError(f"{path}: unexpected properties {sorted(extras)!r}")
        for key, subschema in props.items():
            if key in instance:
                validate_against_schema(instance[key], subschema, f"{path}.{key}")

    if "if" in schema:
        try:
            validate_against_schema(instance, schema["if"], path)
            cond_matched = True
        except SchemaValidationError:
            cond_matched = False
        branch = schema.get("then") if cond_matched else schema.get("else")
        if branch is not None:
            validate_against_schema(instance, branch, path)

    for idx, subschema in enumerate(schema.get("allOf", [])):
        validate_against_schema(instance, subschema, f"{path}[allOf:{idx}]")


class ContractFixturesTest(unittest.TestCase):
    def test_lifetime_contract_distinguishes_entitlement_from_refresh(self):
        schema = json.loads((ROOT / "license-claims.schema.json").read_text(encoding="utf-8"))
        self.assertEqual(schema["if"]["properties"]["plan"]["const"], "lifetime")
        self.assertEqual(schema["then"]["properties"]["expiresAt"], {"type": "null"})
        self.assertEqual(schema["then"]["properties"]["status"], {"const": "active"})
        self.assertEqual(schema["else"]["properties"]["expiresAt"]["type"], "string")

    def test_license_contract_rejects_undeclared_fields_by_design(self):
        schema = json.loads((ROOT / "license-claims.schema.json").read_text(encoding="utf-8"))
        self.assertFalse(schema["additionalProperties"])
        self.assertEqual(set(schema["required"]), set(schema["properties"]))
        self.assertEqual(schema["properties"]["version"]["const"], 1)

    def test_license_contract_matches_activation_controller_status_rules(self):
        schema = json.loads((ROOT / "license-claims.schema.json").read_text(encoding="utf-8"))
        self.assertEqual(schema["properties"]["status"]["enum"], ["trialing", "active"])
        rules = {
            rule["if"]["properties"]["plan"]["const"]: rule["then"]["properties"]
            for rule in schema["allOf"]
        }
        self.assertEqual(rules["trial"]["status"], {"const": "trialing"})
        self.assertEqual(rules["trial"]["expiresAt"]["type"], "string")
        self.assertEqual(rules["monthly"]["status"], {"const": "active"})
        self.assertEqual(rules["monthly"]["expiresAt"]["type"], "string")


class LicenseClaimsSchemaValidationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.schema = json.loads((ROOT / "license-claims.schema.json").read_text(encoding="utf-8"))
        cls.device_v8_id = "2b1a5f42-9c83-8f12-9a14-0a1b2c3d4e5f"
        cls.license_id = "8e6d1c30-4f25-4b78-8e1a-9c7d6e5f4a3b"

    def _base_payload(self, **overrides):
        payload = {
            "version": 1,
            "licenseId": self.license_id,
            "businessId": self.device_v8_id,
            "deviceId": self.device_v8_id,
            "plan": "lifetime",
            "status": "active",
            "issuedAt": "2026-12-26T15:00:00Z",
            "expiresAt": None,
        }
        payload.update(overrides)
        return payload

    def test_accepts_trial_trialing_payload(self):
        payload = self._base_payload(
            plan="trial",
            status="trialing",
            expiresAt="2027-01-03T02:59:59Z",
        )
        validate_against_schema(payload, self.schema)

    def test_accepts_monthly_active_for_1_3_and_6_months(self):
        expiries = {
            1: "2027-01-27T02:59:59Z",
            3: "2027-03-27T02:59:59Z",
            6: "2027-06-27T02:59:59Z",
        }
        for months, expires_at in expiries.items():
            with self.subTest(months=months):
                payload = self._base_payload(
                    plan="monthly",
                    status="active",
                    expiresAt=expires_at,
                )
                validate_against_schema(payload, self.schema)

    def test_accepts_lifetime_active_with_null_expires_at(self):
        payload = self._base_payload(
            plan="lifetime",
            status="active",
            expiresAt=None,
        )
        validate_against_schema(payload, self.schema)

    def test_accepts_review_device_id_uuid_v4_12_months(self):
        parsed = uuid.UUID(REVIEW_DEVICE_ID)
        self.assertEqual(parsed.version, 4)
        self.assertEqual(parsed.variant, uuid.RFC_4122)
        payload = self._base_payload(
            businessId=REVIEW_DEVICE_ID,
            deviceId=REVIEW_DEVICE_ID,
            plan="monthly",
            status="active",
            expiresAt="2027-12-27T02:59:59Z",
        )
        validate_against_schema(payload, self.schema)

    def test_rejects_past_due_status(self):
        for plan in ("trial", "monthly", "lifetime"):
            with self.subTest(plan=plan):
                payload = self._base_payload(
                    plan=plan,
                    status="past_due",
                    expiresAt=None if plan == "lifetime" else "2027-01-27T02:59:59Z",
                )
                with self.assertRaises(SchemaValidationError):
                    validate_against_schema(payload, self.schema)

    def test_rejects_mismatched_plan_and_status_pairs(self):
        invalid_cases = [
            ("trial", "active", "2027-01-03T02:59:59Z"),
            ("monthly", "trialing", "2027-01-27T02:59:59Z"),
            ("lifetime", "trialing", None),
        ]
        for plan, status, expires_at in invalid_cases:
            with self.subTest(plan=plan, status=status):
                payload = self._base_payload(plan=plan, status=status, expiresAt=expires_at)
                with self.assertRaises(SchemaValidationError):
                    validate_against_schema(payload, self.schema)

    def test_rejects_lifetime_with_non_null_expires_at(self):
        payload = self._base_payload(
            plan="lifetime",
            status="active",
            expiresAt="2027-01-27T02:59:59Z",
        )
        with self.assertRaises(SchemaValidationError):
            validate_against_schema(payload, self.schema)

    def test_rejects_timed_plans_with_null_expires_at(self):
        for plan, status in (("trial", "trialing"), ("monthly", "active")):
            with self.subTest(plan=plan):
                payload = self._base_payload(plan=plan, status=status, expiresAt=None)
                with self.assertRaises(SchemaValidationError):
                    validate_against_schema(payload, self.schema)

    def test_rejects_extra_field(self):
        payload = self._base_payload(extra="unexpected")
        with self.assertRaises(SchemaValidationError):
            validate_against_schema(payload, self.schema)

    def test_rejects_version_different_from_one(self):
        for bad_version in (0, 2, "1", True, None):
            with self.subTest(version=bad_version):
                payload = self._base_payload(version=bad_version)
                with self.assertRaises(SchemaValidationError):
                    validate_against_schema(payload, self.schema)

    def test_rejects_invalid_uuid_datetime_and_missing_required_field(self):
        with self.subTest(case="invalid_uuid"):
            payload = self._base_payload(deviceId="not-a-uuid")
            with self.assertRaises(SchemaValidationError):
                validate_against_schema(payload, self.schema)

        with self.subTest(case="invalid_datetime"):
            payload = self._base_payload(issuedAt="26/12/2026")
            with self.assertRaises(SchemaValidationError):
                validate_against_schema(payload, self.schema)

        with self.subTest(case="missing_required"):
            payload = self._base_payload()
            del payload["expiresAt"]
            with self.assertRaises(SchemaValidationError):
                validate_against_schema(payload, self.schema)

    def test_accepts_rfc3339_fractional_seconds_and_lowercase_separators(self):
        cases = [
            ("2026-12-26T15:00:00.5Z", "2026-12-26T15:00:00.500000+00:00"),
            ("2026-12-26T15:00:00.123Z", "2026-12-26T15:00:00.123000+00:00"),
            ("2026-12-26T15:00:00.123456Z", "2026-12-26T15:00:00.123456+00:00"),
            ("2026-12-26T15:00:00.123456789Z", "2026-12-26T15:00:00.123456+00:00"),
            ("2026-12-26t15:00:00.1234z", "2026-12-26T15:00:00.123400+00:00"),
            ("2026-12-26T12:00:00.25-03:00", "2026-12-26T12:00:00.250000-03:00"),
        ]
        for timestamp, expected_iso in cases:
            with self.subTest(timestamp=timestamp):
                self.assertEqual(_normalize_rfc3339_iso(timestamp), expected_iso)
                payload = self._base_payload(issuedAt=timestamp)
                validate_against_schema(payload, self.schema)

    def test_rejects_calendar_invalid_rfc3339_datetime(self):
        for bad_timestamp in (
            "2026-02-30T15:00:00.5Z",
            "2026-12-26T15:00:00+00:99",
            "2026-12-26T15:00:00+24:00",
        ):
            with self.subTest(issuedAt=bad_timestamp):
                if bad_timestamp != "2026-02-30T15:00:00.5Z":
                    self.assertIsNone(_normalize_rfc3339_iso(bad_timestamp))
                payload = self._base_payload(issuedAt=bad_timestamp)
                with self.assertRaises(SchemaValidationError):
                    validate_against_schema(payload, self.schema)

    def test_unsupported_schema_type_or_format_raises_not_implemented(self):
        with self.subTest(case="unsupported_type"):
            with self.assertRaises(NotImplementedError):
                validate_against_schema("x", {"type": "number"})

        with self.subTest(case="unsupported_format"):
            with self.assertRaises(NotImplementedError):
                validate_against_schema("user@example.com", {"type": "string", "format": "email"})

        with self.subTest(case="unsupported_inside_if_is_not_swallowed"):
            conditional_schema = {
                "if": {"properties": {"issuedAt": {"type": "string", "format": "email"}}},
                "then": {"properties": {"plan": {"const": "trial"}}},
                "else": {"properties": {"plan": {"const": "lifetime"}}},
            }
            with self.assertRaises(NotImplementedError):
                validate_against_schema(self._base_payload(), conditional_schema)


if __name__ == "__main__":
    unittest.main()
