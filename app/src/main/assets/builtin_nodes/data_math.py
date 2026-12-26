"""数学运算节点。"""

def run(inputs, config, ctx):
    a = float(inputs.get("a", config.get("a", 0)))
    b = float(inputs.get("b", config.get("b", 0)))
    op = config.get("op", "add")

    if op == "add":
        result = a + b
    elif op == "sub":
        result = a - b
    elif op == "mul":
        result = a * b
    elif op == "div":
        result = a / b if b != 0 else 0
    elif op == "mod":
        result = a % b if b != 0 else 0
    elif op == "pow":
        result = a ** b
    elif op == "min":
        result = min(a, b)
    elif op == "max":
        result = max(a, b)
    elif op == "abs":
        result = abs(a)
    elif op == "round":
        result = round(a, int(b))
    elif op == "floor":
        result = int(a)
    elif op == "ceil":
        import math
        result = math.ceil(a)
    else:
        result = a

    return {"result": result}
