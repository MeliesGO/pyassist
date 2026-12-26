import re
src = open("tools/tests/test_autonomy_ledger.py", encoding="utf-8").read()
i = src.find("class TestDangerToolListParity")
print(src[i:i+1400])
