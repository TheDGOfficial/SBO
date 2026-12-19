import json,sys,pathlib
tool=sys.argv[1]
case=pathlib.Path("scenario").read_text().strip()
path="src/main/"+("kotlin/fixture/Example.kt" if tool=="detekt" else "java/fixture/Example.java")
rows=[(5,"Existing")]
if case in ("mixed","update"): rows += [(20,"InDiff"),(45 if case=="mixed" else 50,"Outside")]
if case=="update": rows += [(55,"Bad\nreport=evil")]
rules=[{"id":rule,"shortDescription":{"text":rule}} for _,rule in rows]
results=[{"ruleId":rule,"level":"warning","message":{"text":"Synthetic test "+rule},"locations":[{"physicalLocation":{"artifactLocation":{"uri":path},"region":{"startLine":line}}}],"properties":{"sboTargets":["test"]}} for line,rule in rows]
json.dump({"version":"2.1.0","runs":[{"tool":{"driver":{"name":"detekt" if tool=="detekt" else "Error Prone","rules":rules}},"results":results}]},open(tool+".sarif","w"))
