"""P02-21 regression. Check the offending query field as well as the status."""
from api_matrix import TZ, datetime, login, params, passed, period, setup, timedelta, unchanged


def main():
    setup(__file__)
    day = (datetime.now(TZ) + timedelta(days=1)).replace(hour=9, minute=0, second=0, microsecond=0)
    path = params("seats", dict(period(day), socketTypes="UNKNOWN"))
    error = unchanged(path, login("student"), status=400, code="VALIDATION_ERROR")
    assert any(field["field"] == "socketTypes" and field["reason"] for field in error["details"]["fields"]), (
        "FAIL P02-21 missing socketTypes field error")
    passed("P02-21")


if __name__ == "__main__":
    main()
