"""After api_matrix_reviews.py, compare stale editable and terminal records.
Only the dedicated G1 fixture's version counters advance to simulate a migrated record.
"""
from api_matrix import call, login, passed, setup, unchanged
from lab import sql
from uuid import UUID


def review_body(violation):
    return dict(expectedVersion="1", reason="记录复核",
                evidence=[dict(kind="RESERVATION", id=violation["reservationId"])])


def main():
    setup(__file__)
    review, owner, other = map(login, ("review","student","other"))
    rows = call("violations", owner)["items"]
    decided, = [v for v in rows if v["appealId"]]
    corrected, = [v for v in rows if v["status"] == "CORRECTED"]
    path = "appeals/"+decided["appealId"]
    current = call(path, owner)
    assert current["status"] == "KEPT" and current["version"] == corrected["version"] == "2"
    unchanged("admin/"+path+"/decision",review,dict(review_body(decided),decision="KEEP"),409,"STATE_CONFLICT")
    unchanged("admin/violations/"+corrected["id"]+"/correct",review,review_body(corrected),409,"STATE_CONFLICT")
    assert call(path, owner) == current and call("violations", owner)["items"] == rows
    print("CHECK terminal state prevents a second decision, including with an outdated version")

    rows = call("violations?status=ACTIVE",other)["items"]
    pending, = [v for v in rows if v["appealId"]]
    active = next(v for v in rows if not v["appealId"])
    appeal = UUID(pending["appealId"])
    violation = UUID(active["id"])
    path = "appeals/"+str(appeal)
    assert call(path,other)["version"] == active["version"] in ("1", "2")
    sql(f"""begin;
        update m1.violation_appeal set version=2 where id='{appeal}' and status='PENDING' and version=1;
        update m1.violation set version=2 where id='{violation}' and status='ACTIVE' and version=1;
        commit;""")
    current = call(path, other)
    rows = call("violations",other)["items"]
    assert current["status"] == "PENDING" and current["version"] == "2"
    assert any(v["id"] == str(violation) and v["status"] == "ACTIVE" and v["version"] == "2" for v in rows)
    for endpoint, body, tag in [("admin/"+path+"/decision", dict(review_body(pending),decision="KEEP"), "P13-12"),
                                ("admin/violations/"+str(violation)+"/correct", review_body(active), "P14-11")]:
        error = unchanged(endpoint, review, body, 409, "VERSION_CONFLICT")
        assert error["details"]["currentVersion"] == "2"
        assert call(path, other) == current and call("violations", other)["items"] == rows
        passed(tag)


if __name__ == "__main__":
    main()
