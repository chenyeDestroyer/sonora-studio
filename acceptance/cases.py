"""Concurrency, quota, user rate window, payment, natural expiry and cold rebuild checks."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import secrets
import time
import uuid
from support import EVIDENCE, activity, http, persist, redis, sql


def until(probe, condition, timeout=25):
    stop = time.monotonic() + timeout
    while True:
        result = probe()
        if condition(result):
            return result
        if time.monotonic() >= stop:
            raise AssertionError(f"Timed out: {result}")
        time.sleep(.2)


def register():
    credentials = {"username":"qa_http_" + uuid.uuid4().hex[:16], "password":secrets.token_urlsafe(20)}
    code, signup = http("POST","/api/auth/register",body=credentials)
    assert code == 200, code
    code, signin = http("POST","/api/auth/login",body=credentials)
    assert code == 200 and signin["userId"] == signup["userId"]
    return signin["token"]


def run(timeout, output):
    a,b = register(),register()
    meet = activity(1)
    rid = str(uuid.uuid4())
    def buy(token, ident, pack=meet):
        return http("POST",f"/api/activities/{pack}/orders",token,{"requestId":ident})
    def order(token, ident):
        return http("GET",f"/api/orders/{ident}",token)[1]["status"]
    def pay(token, ident):
        return http("POST",f"/api/orders/{ident}/pay",token)
    def stock(aid):
        return [int(sql(f"SELECT stock FROM studio_activity WHERE id={aid}")[0][0]),
                int(redis([("HGET",f"sonora:commerce:{{{aid}}}:quota","stock")])[0])]
    output["paid_activity"] = meet
    output["paid_order_id"] = rid
    assert http("GET","/api/me")[0] == 401
    assert http("GET","/api/me",a)[1]["credits"] == 0
    with ThreadPoolExecutor(3) as pool:
        buys = list(pool.map(lambda _: buy(a,rid),range(3)))
    output["same_request_http"] = [code for code,_ in buys]
    assert all(code in (200,202) and body["requestId"]==rid for code,body in buys)
    until(lambda:order(a,rid), lambda s:s=="PENDING_PAYMENT")
    assert http("GET",f"/api/orders/{rid}",b)[0] == 404
    code, body = buy(a,str(uuid.uuid4()))
    output["second_request"] = [code,body.get("reason")]
    assert output["second_request"] == [409,"ALREADY_JOINED"]
    code, body = buy(a,str(uuid.uuid4()))
    output["user_window_limit"] = [code,body.get("message")]
    assert code==429 and "活动" in body["message"]
    code, body = buy(b,str(uuid.uuid4()))
    output["another_buyer_for_sold_out_activity"] = [code,body.get("reason")]
    assert output["another_buyer_for_sold_out_activity"]==[409,"SOLD_OUT"]
    with ThreadPoolExecutor(6) as pool:
        pays = list(pool.map(lambda _: pay(a,rid),range(6)))
    output["six_pay_retries"] = [body["status"] for _,body in pays]
    assert all(code==200 and body["status"]=="PAID" for code,body in pays)
    output["wallet_after_six_payments"] = http("GET","/api/me",a)[1]["credits"]
    assert output["wallet_after_six_payments"] == 20
    # Lose only this newly created fixture's quota hash. SQL is the rebuild authority.
    key = f"sonora:commerce:{{{meet}}}:quota"
    assert redis([("DEL",key)]) == ["1"]
    code, body = buy(b,str(uuid.uuid4()))
    output["cold_rebuild"] = {"http":code, "reason":body.get("reason"), "stock":stock(meet)}
    assert output["cold_rebuild"] == {"http":409,"reason":"SOLD_OUT","stock":[0,0]}
    exp = activity(1)
    expid = str(uuid.uuid4())
    output["expiry_activity"] = exp
    output["expiry_order_id"] = expid
    assert buy(b,expid,exp)[0] in (200,202)
    until(lambda:order(b,expid), lambda s:s=="PENDING_PAYMENT")
    assert stock(exp)==[0,0]
    start = time.monotonic()
    until(lambda:order(b,expid), lambda s:s=="CLOSED",timeout)
    until(lambda:stock(exp),lambda values:values==[1,1],timeout)
    output["expiry_observed_seconds"] = round(time.monotonic()-start,2)
    output["stock_after_close"] = stock(exp)
    output["late_payment_http"] = pay(b,expid)[0]
    output["close_audit_events"] = int(sql(f"SELECT COUNT(*) FROM studio_consumed_event WHERE event_key='close:{expid}'")[0][0])
    assert output["late_payment_http"]==409 and output["close_audit_events"]==1
    assert http("GET","/api/me",b)[1]["credits"]==0
    assert http("POST","/api/auth/logout",a)[0]//100==2 and http("GET","/api/me",a)[0]==401


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--expiry-wait",type=int,default=60)
    results={}
    try:
        run(parser.parse_args().expiry_wait, results)
        results["pass"]=True
    except Exception as exc:
        results["pass"]=False
        results["exception"]=f"{type(exc).__name__}: {exc}"
        raise
    finally:
        stamp=datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
        persist(EVIDENCE/f"{stamp}-cases.json",results)
        print(results,flush=True)
