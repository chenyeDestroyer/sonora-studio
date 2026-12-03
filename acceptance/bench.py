"""Run an isolated JMeter load case and persist auditable CSV and JSON evidence."""
import argparse
from collections import Counter
import csv
from datetime import datetime, timezone
import gzip
import math
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import json
from urllib.request import Request, urlopen
from xml.etree import ElementTree as X
from support import BASE, EVIDENCE, ROOT, activity, identities, persist, redis, sql


def prop(element, name, value, tag="stringProp"):
    child = X.SubElement(element, tag, name=name)
    child.text = str(value)
    return child


def component(tree, kind, gui, name):
    return (X.SubElement(tree, kind, guiclass=gui, testclass=kind, testname=name, enabled="true"),
            X.SubElement(tree, "hashTree"))


def plan(args, target, aid):
    hot = args.mode == "hot"
    root = X.Element("jmeterTestPlan", version="1.2", properties="5.0", jmeter="5.6.3")
    test, children = component(X.SubElement(root, "hashTree"), "TestPlan", "TestPlanGui", "Sonora acceptance")
    X.SubElement(test, "elementProp", name="TestPlan.user_defined_variables", elementType="Arguments")
    group, items = component(children, "ThreadGroup", "ThreadGroupGui", "Local HTTP clients")
    loop = X.SubElement(group, "elementProp", name="ThreadGroup.main_controller", elementType="LoopController")
    prop(loop, "LoopController.loops", -1)
    prop(group, "ThreadGroup.num_threads", args.threads)
    prop(group, "ThreadGroup.ramp_time", 2)
    prop(group, "ThreadGroup.scheduler", str(hot).lower(), "boolProp")
    prop(group, "ThreadGroup.duration", args.seconds)
    prop(group, "ThreadGroup.on_sample_error", "continue")
    if not hot:
        data, _ = component(items, "CSVDataSet", "TestBeanGUI", "One distinct user and request per row")
        for name, value in {"filename":"${__P(fixture)}", "variableNames":"token,requestId", "delimiter":",",
                            "fileEncoding":"UTF-8", "shareMode":"shareMode.all"}.items():
            prop(data, name, value)
        prop(data, "recycle", "false", "boolProp")
        prop(data, "stopThread", "true", "boolProp")
    if args.rate:
        timer, _ = component(items, "ConstantThroughputTimer", "TestBeanGUI", "Bound offered sample rate")
        # Per-thread pacing keeps the target interval above the timer's 1 ms precision.
        prop(timer, "throughput", args.rate * 60 / args.threads)
        prop(timer, "calcMode", 0, "intProp")
    sampler, nested = component(items, "HTTPSamplerProxy", "HttpTestSampleGui", args.mode)
    arguments = X.SubElement(sampler, "elementProp", name="HTTPsampler.Arguments", elementType="Arguments")
    parameters = X.SubElement(arguments, "collectionProp", name="Arguments.arguments")
    if not hot:
        prop(sampler, "HTTPSampler.postBodyRaw", "true", "boolProp")
        body = X.SubElement(parameters, "elementProp", name="", elementType="HTTPArgument")
        prop(body, "HTTPArgument.always_encode", "false", "boolProp")
        prop(body, "Argument.value", '{"requestId":"${requestId}"}')
        prop(body, "Argument.metadata", "=")
        manager, _ = component(nested, "HeaderManager", "HeaderPanel", "Authentication and JSON")
        headers = X.SubElement(manager, "collectionProp", name="HeaderManager.headers")
        for name, value in [("Authorization", "Bearer ${token}"), ("Content-Type", "application/json")]:
            header = X.SubElement(headers, "elementProp", name="", elementType="Header")
            prop(header, "Header.name", name)
            prop(header, "Header.value", value)
    path = f"/api/activities/{aid}" + ("" if hot else "/orders")
    for name, value in {"domain":"127.0.0.1", "port":os.getenv("SONORA_PORT","8186"), "protocol":"http",
                        "path":path, "method":"GET" if hot else "POST", "connect_timeout":"5000",
                        "response_timeout":"30000", "implementation":"HttpClient4"}.items():
        prop(sampler, "HTTPSampler." + name, value)
    prop(sampler, "HTTPSampler.use_keepalive", "true", "boolProp")
    assertion, _ = component(nested, "JSR223Assertion", "TestBeanGUI", "Check business response")
    prop(assertion, "scriptLanguage", "groovy")
    prop(assertion, "cacheKey", "true")
    predicate = (f"obj.id == {aid}L && obj.credits > 0" if hot else
                 f"obj.activityId == {aid}L && obj.requestId == vars.get('requestId') "
                 "&& obj.status in ['PROCESSING','PENDING_PAYMENT']")
    prop(assertion, "script", "if (prev.isSuccessful()) {\n"
         "  def obj = new groovy.json.JsonSlurper().parse(prev.getResponseData())\n"
         f"  if (!({predicate})) {{ AssertionResult.setFailure(true); "
         "AssertionResult.setFailureMessage('Unexpected business response') }\n}")
    X.indent(root)
    X.ElementTree(root).write(target, encoding="utf-8", xml_declaration=True)


def summarize(path):
    elapsed = []
    codes = Counter()
    failures = http_failures = 0
    start = end = None
    with path.open(encoding="utf-8-sig", newline="") as stream:
        for row in csv.DictReader(stream):
            latency = int(row["elapsed"])
            sent = int(row["timeStamp"])
            code = row["responseCode"]
            elapsed.append(latency)
            codes[code] += 1
            failures += row["success"] != "true"
            http_failures += not code.startswith("2")
            start = sent if start is None else min(start,sent)
            end = sent+latency if end is None else max(end,sent+latency)
    if not elapsed:
        raise RuntimeError("JMeter did not record any requests")
    elapsed.sort()
    seconds = max(0.001, (end - start) / 1000)
    count = len(elapsed)
    return {"samples":count,"span_seconds":seconds,"qps":round(count/seconds,2),
            "p50_ms":elapsed[math.ceil(count*.5)-1], "p95_ms":elapsed[math.ceil(count*.95)-1],
            "p99_ms":elapsed[math.ceil(count*.99)-1],"max_ms":elapsed[-1],"failed":failures,
            "http_errors":http_failures,"http_error_pct":round(100*http_failures/count,4),
            "response_codes":dict(codes)}


def archive_jtl(path):
    with path.open("rb") as raw,gzip.open(path.with_suffix(".jtl.gz"),"wb",compresslevel=4) as packed:
        shutil.copyfileobj(raw,packed)


def inventory(aid):
    row = sql(f"""START TRANSACTION WITH CONSISTENT SNAPSHOT; SELECT COUNT(*),COUNT(DISTINCT o.user_id),
              COUNT(e.event_key),COALESCE(SUM(o.status='PENDING_PAYMENT'),0)
              FROM studio_order o LEFT JOIN studio_consumed_event e
              ON e.event_key=CONCAT('create:',o.request_id) WHERE o.activity_id={aid};
              SELECT COUNT(*),COUNT(DISTINCT user_id) FROM studio_order_request WHERE activity_id={aid};
              SELECT stock FROM studio_activity WHERE id={aid}; COMMIT;""")
    stock = redis([("HGET", f"sonora:commerce:{{{aid}}}:quota", "stock")])[0]
    return dict(zip(("orders","distinct_buyers","creation_events","pending_payment","requests",
                     "distinct_request_users","db_stock","redis_stock"),
                    [int(value) for group in row for value in group] + [None if stock is None else int(stock)]))


def cache_stats():
    key = os.getenv("SONORA_ADMIN_KEY")
    config = ROOT / ".runtime" / "catalog-admin.key"
    if not key and config.is_file():
        key = config.read_text().strip()
    if key:
        request = Request(BASE+"/api/admin/cache",headers={"X-Studio-Admin":key})
        with urlopen(request,timeout=5) as response:
            return json.load(response)
    return {}


def main():
    cli = argparse.ArgumentParser()
    cli.add_argument("mode",choices=["hot","orders"])
    cli.add_argument("--threads",type=int,default=48)
    cli.add_argument("--seconds",type=int,default=60)
    cli.add_argument("--users",type=int,default=5000)
    cli.add_argument("--rate",type=int,default=None,help="Maximum offered requests/s (hot default unlimited, orders default 150)")
    cli.add_argument("--settle",type=int,default=180)
    args = cli.parse_args()
    hot = args.mode == "hot"
    if args.rate is None:
        args.rate = 0 if hot else 150
    aid = 1 if hot else activity(args.users)
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    run = EVIDENCE / f"{stamp}-{args.mode}"
    run.mkdir(parents=True)
    plan(args, run / "plan.jmx", aid)
    java = os.getenv("SONORA_TEST_JAVA", "java")
    jmeter = Path(os.environ["JMETER_HOME"])
    with tempfile.TemporaryDirectory() as temp:
        fixture = Path(temp) / "sessions.csv"
        if not hot:
            with fixture.open("w",encoding="utf-8",newline="") as stream:
                csv.writer(stream).writerows((token, rid) for _,token,rid in identities(args.users))
        command = [java,"-Xms256m","-Xmx768m","-jar",str(jmeter/"bin"/"ApacheJMeter.jar"),
                   "-n","-t",str(run/"plan.jmx"),"-l",str(run/"samples.jtl"),"-j",str(run/"jmeter.log"),
                   "-Jfixture="+str(fixture),"-Jjmeter.save.saveservice.timestamp_format=ms"]
        before = cache_stats() if hot else {}
        subprocess.run(command,cwd=run,check=True,timeout=max(900,args.seconds+120))
    result = {"config":vars(args), "activity":aid, **summarize(run/"samples.jtl")}
    passed = result["failed"]==0
    if hot:
        after = cache_stats()
        result["service_cache_counter_delta"] = {key:value-before[key] for key,value in after.items() if key in before}
        passed &= result["span_seconds"] >= args.seconds-2
    else:
        waiting_since = time.monotonic()
        stop = waiting_since+args.settle
        result["immediately_after_jmeter"] = inventory(aid)
        while (data := inventory(aid))["orders"] < args.users and time.monotonic() < stop:
            time.sleep(2)
        result["reconciled"] = data
        result["reconciliation_wait_seconds"] = round(time.monotonic()-waiting_since,2)
        passed &= (result["samples"]==args.users and all(data[k]==args.users for k in
                   ("orders","distinct_buyers","creation_events","pending_payment","requests","distinct_request_users"))
                   and data["db_stock"]==data["redis_stock"]==0)
    result["pass"] = bool(passed)
    persist(run/"summary.json",result)
    archive_jtl(run/"samples.jtl")
    print(result,flush=True)
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
