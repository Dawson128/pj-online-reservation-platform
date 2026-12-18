"""Use the three fresh g1other violations from due.sql. Synthetic local stack only."""
from flow import call, login, passed, invalid, uid, cancel, period, params, datetime, timedelta, timezone
from hashlib import sha256
from pathlib import Path


def main():
    print("reviews.py",sha256(Path(__file__).read_bytes()).hexdigest())
    print("flow.py",sha256(Path(__file__).with_name("flow.py").read_bytes()).hexdigest())
    user, outsider, reviewer = map(login, ("other", "student", "review"))
    rows = [v for v in call("violations?status=ACTIVE&pageSize=100", user)["items"] if not v["appealId"]]
    assert len(rows) >= 3
    for index, row in enumerate(rows[:3]):
        direct = index == 2
        text = "诉" * (1000 if index == 1 else 1)
        path = "violations/" + row["id"] + "/appeals"
        payload = dict(text=text)
        if index == 0:
            invalid(path,user,dict(text=""))
            invalid(path,user,dict(text="诉"*1001))
            invalid(path,user,dict(text=text,extra=True))
            invalid(path,user,payload,key=False)
            call(path,user,payload,403,csrf=False)
            call(path,outsider,payload,404,"NOT_FOUND")
            passed("P10-04","P10-08","P10-09","P10-14","P10-17")
        key = uid()
        a = call(path,user,payload,201,key=key,replay=False)
        assert a["text"] == text and a["status"] == "PENDING" and a["violation"]["status"] == "ACTIVE"
        assert call(path,user,payload,201,key=key,replay=True) == a
        call(path,user,dict(text="修改"),409,"IDEMPOTENCY_CONFLICT",key)
        call(path,user,payload,409,"DUPLICATE_APPEAL")
        detail = "appeals/" + a["id"]
        assert call(detail,user) == a
        if index == 0:
            call(detail,outsider,status=404,code="NOT_FOUND")
            invalid(detail+"?extra=true",user)
            day=(datetime.now(timezone(timedelta(hours=8)))+timedelta(days=1)).replace(hour=14,minute=0,second=0,microsecond=0)
            q=period(day)
            seat=call(params("seats",q),user)["items"][0]["seat"]
            proof=call("reservations",user,dict(seatId=seat["id"],**q),201)
            cancel(user, proof)
            passed("P10-01","P10-02","P10-10","P10-11","P10-12","P10-15","P10-18","P12-02","P12-04")
        elif index==1:
            passed("P10-16")
        command = ("admin/violations/" + row["id"] + "/correct") if direct else ("admin/" + detail + "/decision")
        reason = "核" * (1000 if index == 1 else 1)
        target = dict(expectedVersion=row["version"] if direct else a["version"],reason=reason,
                      evidence=[dict(kind="RESERVATION",id=row["reservationId"])])
        if not direct:
            target.update(decision="KEEP")
        if index != 1:
            invalid(command,reviewer,dict(target,extra=True))
            invalid(command,reviewer,target,key=False)
            call(command,reviewer,target,403,csrf=False)
            invalid(command,reviewer,dict(target,expectedVersion=1))
            invalid(command,reviewer,dict(target,reason=""))
            invalid(command,reviewer,dict(target,reason="核"*1001))
            invalid(command,reviewer,dict(target,evidence=[]))
            invalid(command,reviewer,dict(target,evidence=target["evidence"]*21))
            invalid(command,reviewer,dict(target,evidence=[dict(kind="RESERVATION",id=proof["id"])]))
            call(command,reviewer,dict(target,evidence=[dict(kind="WORK_ORDER",id=uid())]),403,"FORBIDDEN")
            assert call(detail,user) == a
            if direct:
                passed("P14-05","P14-06","P14-07","P14-12","P14-13","P14-16","P14-17","P14-18","P14-19","P14-20")
            else:
                passed("P13-06","P13-07","P13-08","P13-13","P13-14","P13-17","P13-18","P13-19","P13-20","P13-21")
        key=uid()
        result=call(command,reviewer,target,key=key,replay=False)
        assert result==call(command,reviewer,target,key=key,replay=True)
        call(command,reviewer,dict(target,reason="另一理由"),409,"IDEMPOTENCY_CONFLICT",key)
        call(command,reviewer,dict(target,expectedVersion=result["version"]),409,"STATE_CONFLICT")
        after=call(detail,user)
        assert after["decisionReason"]==reason and after["decidedAt"] and after["reviewerId"]
        assert after["evidence"]==target["evidence"] and after["violation"]["occurredAt"]==row["occurredAt"]
        if direct:
            assert result["status"]==after["status"]=="CORRECTED" and after["violation"]==result
            assert result["correction"]["reason"]==reason
            passed("P14-01","P14-02","P14-08","P14-09","P14-14")
        else:
            assert after["status"]=="KEPT" and after["violation"]["status"]=="ACTIVE"
            if index==0:
                passed("P12-01","P13-01","P13-04","P13-09","P13-10","P13-15")
            else:
                passed("P13-16")
    print("Review HTTP scenarios complete")


if __name__ == "__main__":
    main()
