"""Check independent coverage inventories and financial expectations without any application imports."""
from pathlib import Path
import json
import re

root = Path(__file__).resolve().parent

def load(name):
    return json.loads((root / (name+".json")).read_text())

def equal(actual, expected, check):
    if actual != expected:
        raise SystemExit(f"{check} mismatch. Expected {expected}, received {actual}")

def rows(doc, header):
    table = []
    fields = None
    for line in (root.parents[1] / (doc + ".md")).read_text().splitlines():
        if not line.startswith("|"):
            fields = None
            continue
        cells = [s.strip() for s in line.strip("|").split("|")]
        if cells[0] == header:
            fields = cells
        elif fields and not re.fullmatch(r":?-+:?",cells[0]):
            table.append(dict(zip(fields,cells,strict=True)))
    return table

for name, doc, header, expected in [
        ("authority","ORGANIZATION","Role and scope",30),
        ("chart","CHART","GL",50),
        ("products","PRODUCTS","ID",21),
        ("channels","CHANNELS","Application",10),
        ("screens","SCREENS","ID and ticket",39)]:
    source = rows(doc,header)
    equal(len(source),expected,doc)
    if name == "chart":
        source = [dict(zip(("code","name","normal","book","detail"),row.values(),strict=True)) for row in source]
    equal(load(name),source,name)
    print(f"{name} verified {expected} rows")

payroll = load("payroll")
opening, deposit, salary, withdrawal = (int(e["amountPiastres"]) for e in payroll["events"])
cash = opening + deposit - withdrawal
gross = opening + deposit + salary + withdrawal
equal({k:int(v) for k,v in payroll["closing"].items()},
      dict(company=deposit-salary,employee=salary-withdrawal,cashA=deposit,cashB=opening-withdrawal,
           capital=opening,totalCash=cash,grossDebits=gross,grossCredits=gross),"payroll")
equal((gross,cash),(1850000,1450000),"payroll totals")
dual = load("dual-book")["scenarios"]
loan = dual["conventionalLoanAccrual"]
equal(int(loan["principalPiastres"])*int(loan["annualRatePercent"])*loan["daysElapsed"],
      int(loan["accruedInterestPiastres"])*36500, "interest")
sale = dual["islamicMurabahaSale"]
equal(int(sale["grossSalePricePiastres"])-int(sale["collectedPiastres"]),
      int(sale["grossOutstandingAfterOnePaymentPiastres"]), "sale")
crisis = load("crisis")["scenarios"]
for name,stage,liabilities,equity in [
    ("lossFixture","afterAllowance","customerDepositsPiastres",6000),
    ("lossFixture","afterWriteOff","customerDepositsPiastres",6000),
    ("insolvencyRun","afterAllowance","customerDepositsPiastres",-2000),
    ("insolvencyRun","conditionalEligibleFunding","totalLiabilitiesPiastres",-2000)]:
    result = crisis[name][stage]
    equal(int(result["netAssetsPiastres"])-int(result[liabilities]),equity,name)
    equal(int(result["equityPiastres"]),equity,stage)
print("Synthetic payroll, accrual, sale, loss and insolvency expectations reconciled")
