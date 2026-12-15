#!/usr/bin/env python3
"""生成 lab-vectors.json（Java 的 LabCanonTest 与 vmlab.py --selftest 读同一份）。

用法：  python3 -I lab_gen_vectors.py            # 重写 lab-vectors.json
        python3 -I lab_gen_vectors.py --check    # 只比对，文件与生成结果不一致就退出 1（check-lab.sh 用）

期望值的来源：accept 的 canonical 和 reject 的短码都是手写的字面量；sig 用标准库 hmac 对「手写 canonical」直接算，
不经过 vmlab.canon，所以向量与被测实现是独立的。生成时再用 vmlab 的实现交叉检查一遍，不一致就中止。
文件本身是纯 ASCII 且能被严格解析器读（Java 的 Json 也用它读）；输入内容是 text（可打印 ASCII）或 hex（任意字节）。
"""
import base64, hashlib, hmac, importlib.util, json, os, sys

sys.dont_write_bytecode = True                      # 不在 tools/ 里留 __pycache__
HERE = os.path.dirname(os.path.realpath(__file__))
OUT = os.path.join(HERE, "lab-vectors.json")
KEY = bytes(range(32))
KEY2 = bytes(range(1, 33))
CMD, RES = b"vmlab-cmd-v1\n", b"vmlab-res-v1\n"

def b64u(b): return base64.urlsafe_b64encode(b).decode().rstrip("=")
def mac(key, prefix, canonical): return "hmac-sha256:" + hmac.new(key, prefix + canonical.encode("ascii"), hashlib.sha256).hexdigest()

def inp(data):
    """text（全是可打印 ASCII）或 hex。"""
    if isinstance(data, str): data = data.encode("latin-1")
    if all(0x20 <= c <= 0x7e for c in data): return {"text": data.decode("ascii")}
    return {"hex": data.hex()}

def case(name, data, **kw):
    d = {"name": name}; d.update(inp(data)); d.update(kw); return d

# ---------- accept：能解析，规范化后必须等于 canonical（手写） ----------
PROTO_CANON = ('{"action":"vm_boot","created":1797304500,"expires":1797305400,"id":"20261215T031500Z-a3f9c1","kid":"k1",'
               '"nonce":"00112233445566778899aabbccddeeff","params":{"gfx_mode":0,"preset":"default","then":"stop","timeout_s":300},'
               '"session":"s-7f3a9c","v":1}')
PROTO_PRETTY = (b'{\n "action": "vm_boot",\n "created": 1797304500,\n "expires": 1797305400,\n "id": "20261215T031500Z-a3f9c1",\n'
                b' "kid": "k1",\n "nonce": "00112233445566778899aabbccddeeff",\n "params": {\n  "gfx_mode": 0,\n  "preset": "default",\n'
                b'  "then": "stop",\n  "timeout_s": 300\n },\n "session": "s-7f3a9c",\n "v": 1\n}\n')
ALL_PRINTABLE = "".join(chr(c) for c in range(0x20, 0x7f))
ALL_ESC = ALL_PRINTABLE.replace("\\", "\\\\").replace('"', '\\"')     # 文本里的写法 = 规范化后的写法
ACCEPT = [
    case("empty_object", "{}", canonical="{}"),
    case("sorted_keys", '{"b":1,"a":2}', canonical='{"a":2,"b":1}'),
    case("sort_by_byte_order", '{"~":0,"b":1,"a":2,"_":3,"B":4,"A":5,"1":6," ":7}',
         canonical='{" ":7,"1":6,"A":5,"B":4,"_":3,"a":2,"b":1,"~":0}'),
    case("sort_prefix_keys", '{"aa":1,"a-":2,"a":3,"b":4}', canonical='{"a":3,"a-":2,"aa":1,"b":4}'),
    case("whitespace_variants", b' \t{\r\n "b" :\t[ 1 ,\n2 ] ,"a"\r\n:true }\n\r ', canonical='{"a":true,"b":[1,2]}'),
    case("protocol_pretty", PROTO_PRETTY, canonical=PROTO_CANON),
    case("depth_4_objects", '{"a":{"b":{"c":{"d":1}}}}', canonical='{"a":{"b":{"c":{"d":1}}}}'),
    case("depth_4_mixed", '{"a":[1,[2,[3]],{"x":true}]}', canonical='{"a":[1,[2,[3]],{"x":true}]}'),
    case("empty_containers", '{"a":[],"b":{},"c":""}', canonical='{"a":[],"b":{},"c":""}'),
    case("empty_key", '{"":1}', canonical='{"":1}'),
    case("int32_bounds", '{"hi":2147483647,"lo":-2147483648,"z":0,"m":-1}', canonical='{"hi":2147483647,"lo":-2147483648,"m":-1,"z":0}'),
    case("bools", '{"t":true,"f":false}', canonical='{"f":false,"t":true}'),
    case("escapes_quote_backslash", '{"q":"a\\"b\\\\c"}', canonical='{"q":"a\\"b\\\\c"}'),
    case("backslash_then_quote", '{"q":"\\\\\\""}', canonical='{"q":"\\\\\\""}'),
    case("all_printable_ascii", '{"s":"%s"}' % ALL_ESC, canonical='{"s":"%s"}' % ALL_ESC),
    case("slash_and_u_are_plain", '{"s":"a/b u0041 \\\\u0041"}', canonical='{"s":"a/b u0041 \\\\u0041"}'),
    case("sig_key_is_ordinary", '{"v":1,"sig":"x"}', canonical='{"sig":"x","v":1}'),
    case("array_of_objects", '{"l":[{"b":1,"a":2},{"c":[]}]}', canonical='{"l":[{"a":2,"b":1},{"c":[]}]}'),
    case("string_128", '{"s":"%s"}' % ("x" * 128), canonical='{"s":"%s"}' % ("x" * 128)),
]

# ---------- sign：文档里自带 sig；canonical 是去掉 sig 的规范串（手写），sig 由标准库 hmac 现算 ----------
def signed(body_canon, body, prefix, key=KEY, text=None, name=None):
    """body 是要放进文档的字典（不含 sig），body_canon 是手写的规范串。"""
    sig = mac(key, prefix, body_canon)
    doc = dict(body); doc["sig"] = sig
    raw = (text(doc) if text else json.dumps(doc, sort_keys=True, indent=1) + "\n").encode("ascii")
    d = case(name, raw, prefix="cmd" if prefix == CMD else "res", canonical=body_canon, sig=sig)
    if key != KEY: d["key_b64u"] = b64u(key)
    return d

RES_BODY = {"v": 1, "id": "20261215T031500Z-a3f9c1", "nonce": "00112233445566778899aabbccddeeff", "state": "done", "code": "ok",
            "metrics": {"booted": True, "cpu_pct": 12, "stage": "login", "rss_mb": 812},
            "digest": {"sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", "chars": 0, "truncated": False}}
RES_CANON = ('{"code":"ok","digest":{"chars":0,"sha256":"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855","truncated":false},'
             '"id":"20261215T031500Z-a3f9c1","metrics":{"booted":true,"cpu_pct":12,"rss_mb":812,"stage":"login"},'
             '"nonce":"00112233445566778899aabbccddeeff","state":"done","v":1}')
ESC_BODY = {"v": 1, "action": "cancel", "params": {"note": 'a"b\\c'}, "session": "*"}
ESC_CANON = '{"action":"cancel","params":{"note":"a\\"b\\\\c"},"session":"*","v":1}'
NEST_BODY = {"v": 1, "action": "x.y", "params": {"l": [1, [2, True]]}, "session": "s-000000"}
NEST_CANON = '{"action":"x.y","params":{"l":[1,[2,true]]},"session":"s-000000","v":1}'
PROTO_BODY = {"v": 1, "id": "20261215T031500Z-a3f9c1", "action": "vm_boot",
              "params": {"preset": "default", "gfx_mode": 0, "timeout_s": 300, "then": "stop"},
              "created": 1797304500, "expires": 1797305400, "nonce": "00112233445566778899aabbccddeeff",
              "session": "s-7f3a9c", "kid": "k1"}
SIGN = [
    signed(PROTO_CANON, PROTO_BODY, CMD, name="protocol_md_vector"),
    signed(PROTO_CANON, PROTO_BODY, CMD, name="protocol_md_vector_compact", text=lambda d: json.dumps(d, separators=(",", ":"))),
    signed(PROTO_CANON, PROTO_BODY, CMD, name="protocol_md_vector_reversed_keys",
           text=lambda d: json.dumps(dict(sorted(d.items(), reverse=True)), separators=(", ", ": "))),
    signed(RES_CANON, RES_BODY, RES, name="result_envelope"),
    signed(RES_CANON, RES_BODY, CMD, name="result_body_with_cmd_prefix_differs"),
    signed(ESC_CANON, ESC_BODY, CMD, name="escaped_string"),
    signed(NEST_CANON, NEST_BODY, CMD, name="nested_list"),
    signed(PROTO_CANON, PROTO_BODY, CMD, key=KEY2, name="other_key"),
]

# ---------- verify_bad：能解析，但验签必须失败 ----------
def doc_text(d): return json.dumps(d, sort_keys=True, indent=1) + "\n"
GOOD = dict(PROTO_BODY, sig=PROTO_SIG if False else mac(KEY, CMD, PROTO_CANON))
GOODSIG = GOOD["sig"]
RES_GOOD = dict(RES_BODY, sig=mac(KEY, RES, RES_CANON))
def bad(name, d, prefix="cmd", key=None):
    t = d if isinstance(d, str) else doc_text(d)
    c = case(name, t.encode("ascii"), prefix=prefix)
    if key: c["key_b64u"] = b64u(key)
    return c
def mut(d, **kw):
    o = dict(d)
    for k, v in kw.items():
        if v is KeyError: o.pop(k, None)
        else: o[k] = v
    return o
VERIFY_BAD = [
    bad("tampered_action", mut(GOOD, action="vm_stop")),
    bad("tampered_param", mut(GOOD, params=dict(GOOD["params"], timeout_s=301))),
    bad("tampered_nonce", mut(GOOD, nonce="00112233445566778899aabbccddeeee")),
    bad("tampered_created", mut(GOOD, created=1797304501)),
    bad("extra_key_after_signing", mut(GOOD, extra=1)),
    bad("missing_key", mut(GOOD, kid=KeyError)),
    bad("cmd_signature_under_res_prefix", GOOD, prefix="res"),
    bad("res_signature_under_cmd_prefix", RES_GOOD, prefix="cmd"),
    bad("wrong_key", GOOD, key=KEY2),
    bad("sig_missing", mut(GOOD, sig=KeyError)),
    bad("sig_is_int", mut(GOOD, sig=7)),
    bad("sig_is_list", mut(GOOD, sig=[GOODSIG])),
    bad("sig_uppercase_hex", mut(GOOD, sig="hmac-sha256:" + GOODSIG[12:].upper())),
    bad("sig_wrong_tag", mut(GOOD, sig="hmac-sha1:" + GOODSIG[12:])),
    bad("sig_no_tag", mut(GOOD, sig=GOODSIG[12:])),
    bad("sig_truncated", mut(GOOD, sig=GOODSIG[:-1])),
    bad("sig_extra_char", mut(GOOD, sig=GOODSIG + "0")),
    bad("sig_trailing_space", mut(GOOD, sig=GOODSIG + " ")),
    bad("sig_empty", mut(GOOD, sig="")),
    bad("sig_flipped_last_nibble", mut(GOOD, sig=GOODSIG[:-1] + ("0" if GOODSIG[-1] != "0" else "1"))),
]

# ---------- reject：必须拒绝，短码必须等于 code（每条只放一个缺陷，多缺陷时哪个先报不保证） ----------
def rej(name, data, code): return case(name, data, code=code)
DEEP5_OBJ = '{"a":{"a":{"a":{"a":{"a":1}}}}}'
REJECT = [
    # 重复键
    rej("dup_top", '{"a":1,"a":2}', "dup_key"),
    rej("dup_same_value", '{"a":1,"a":1}', "dup_key"),
    rej("dup_nested", '{"o":{"k":1,"k":2}}', "dup_key"),
    rej("dup_in_array_object", '{"l":[{"k":1,"k":2}]}', "dup_key"),
    rej("dup_after_other_keys", '{"a":1,"b":2,"c":3,"b":4}', "dup_key"),
    # float
    rej("float_1_5", '{"a":1.5}', "float"),
    rej("float_exp", '{"a":1e3}', "float"),
    rej("float_exp_upper_sign", '{"a":1E+2}', "float"),
    rej("float_neg_zero", '{"a":-0.0}', "float"),
    rej("float_zero_point", '{"a":0.5}', "float"),
    rej("float_integral", '{"a":1.0}', "float"),
    rej("float_in_array", '{"a":[1,2.5]}', "float"),
    rej("float_huge_exp", '{"a":1E400}', "float"),
    # null
    rej("null_value", '{"a":null}', "null"),
    rej("null_in_array", '{"a":[null]}', "null"),
    rej("null_nested", '{"a":{"b":null}}', "null"),
    # 非 ASCII
    rej("nonascii_value", b'{"a":"\xc3\xa9"}', "non_ascii"),
    rej("nonascii_key", b'{"\xc3\xa9":1}', "non_ascii"),
    rej("nonascii_bom", b'\xef\xbb\xbf{}', "non_ascii"),
    rej("nonascii_nbsp_outside", b'{"a":1}\xc2\xa0', "non_ascii"),
    rej("nonascii_u2028_in_string", b'{"a":"\xe2\x80\xa8"}', "non_ascii"),
    rej("nonascii_latin1_byte", b'{"a":"\xe9"}', "non_ascii"),
    rej("nonascii_0x80", b'{"a":"\x80"}', "non_ascii"),
    rej("nonascii_after_backslash", b'{"a":"\\\xc3\xa9"}', "non_ascii"),
    # 转义（只认 \" 和 \\）
    rej("escape_u0041", '{"a":"\\u0041"}', "bad_escape"),
    rej("escape_u0000", '{"a":"\\u0000"}', "bad_escape"),
    rej("escape_u00e9", '{"a":"\\u00e9"}', "bad_escape"),
    rej("escape_surrogate", '{"a":"\\ud800"}', "bad_escape"),
    rej("escape_n", '{"a":"x\\ny"}', "bad_escape"),
    rej("escape_t", '{"a":"x\\ty"}', "bad_escape"),
    rej("escape_r", '{"a":"\\r"}', "bad_escape"),
    rej("escape_b", '{"a":"\\b"}', "bad_escape"),
    rej("escape_f", '{"a":"\\f"}', "bad_escape"),
    rej("escape_slash", '{"a":"\\/"}', "bad_escape"),
    rej("escape_x", '{"a":"\\x41"}', "bad_escape"),
    rej("escape_space", '{"a":"\\ "}', "bad_escape"),
    rej("escape_u_in_key", '{"\\u0061":1}', "bad_escape"),
    rej("escape_digit", '{"a":"\\1"}', "bad_escape"),
    # 整数越界
    rej("int_2147483648", '{"a":2147483648}', "int_range"),
    rej("int_neg_2147483649", '{"a":-2147483649}', "int_range"),
    rej("int_20_digits", '{"a":99999999999999999999}', "int_range"),
    rej("int_in_array", '{"a":[1,2147483648]}', "int_range"),
    rej("int_4400_digits", '{"a":' + "9" * 4400 + '}', "int_range"),
    rej("int_11_digits_leading", '{"a":10000000000}', "int_range"),
    rej("int_neg_big", '{"a":-99999999999}', "int_range"),
    # 嵌套
    rej("depth_5_objects", DEEP5_OBJ, "depth"),
    rej("depth_5_arrays_in_object", '{"a":[[[[1]]]]}', "depth"),
    rej("depth_5_mixed", '{"a":[{"b":[[0]]}]}', "depth"),
    rej("depth_very_deep", '{"a":' + "[" * 200 + "]" * 200 + "}", "depth"),
    # 字符串里的控制字符
    rej("ctl_0x01_in_string", b'{"a":"\x01"}', "control_char"),
    rej("ctl_raw_newline_in_string", b'{"a":"x\ny"}', "control_char"),
    rej("ctl_raw_tab_in_string", b'{"a":"x\ty"}', "control_char"),
    rej("ctl_raw_cr_in_string", b'{"a":"x\ry"}', "control_char"),
    rej("ctl_del_in_string", b'{"a":"\x7f"}', "control_char"),
    rej("ctl_nul_in_string", b'{"a":"\x00"}', "control_char"),
    rej("ctl_0x1f_in_key", b'{"\x1f":1}', "control_char"),
    # 顶层
    rej("empty_input", b'', "empty"),
    rej("whitespace_only", b' \t\r\n', "empty"),
    rej("top_array", '[1]', "not_object"),
    rej("top_string", '"x"', "not_object"),
    rej("top_number", '1', "not_object"),
    rej("top_true", 'true', "not_object"),
    rej("top_null", 'null', "not_object"),
    # 语法
    rej("trailing_comma_obj", '{"a":1,}', "syntax"),
    rej("trailing_comma_arr", '{"a":[1,]}', "syntax"),
    rej("leading_comma", '{,"a":1}', "syntax"),
    rej("double_comma", '{"a":1,,"b":2}', "syntax"),
    rej("single_quotes", "{'a':1}", "syntax"),
    rej("unquoted_key", '{a:1}', "syntax"),
    rej("missing_colon", '{"a" 1}', "syntax"),
    rej("missing_comma", '{"a":1 "b":2}', "syntax"),
    rej("missing_value", '{"a":}', "syntax"),
    rej("unterminated_string", '{"a":"x}', "syntax"),
    rej("unterminated_object", '{"a":1', "syntax"),
    rej("unterminated_array", '{"a":[1', "syntax"),
    rej("trailing_garbage", '{"a":1} x', "syntax"),
    rej("two_objects", '{}{}', "syntax"),
    rej("leading_zero", '{"a":01}', "syntax"),
    rej("neg_leading_zero", '{"a":-01}', "syntax"),
    rej("plus_sign", '{"a":+1}', "syntax"),
    rej("lone_minus", '{"a":-}', "syntax"),
    rej("neg_zero", '{"a":-0}', "syntax"),
    rej("hex_number", '{"a":0x10}', "syntax"),
    rej("nan", '{"a":NaN}', "syntax"),
    rej("infinity", '{"a":Infinity}', "syntax"),
    rej("neg_infinity", '{"a":-Infinity}', "syntax"),
    rej("capital_true", '{"a":True}', "syntax"),
    rej("truex", '{"a":truex}', "syntax"),
    rej("nul_prefix", '{"a":nul}', "syntax"),
    rej("comment_block", '{"a":1/*x*/}', "syntax"),
    rej("comment_line", b'{"a":1}//x\n', "syntax"),
    rej("form_feed_ws", b'{\x0c"a":1}', "syntax"),
    rej("vtab_ws", b'{\x0b"a":1}', "syntax"),
    rej("key_not_string", '{1:2}', "syntax"),
    rej("close_bracket_mismatch", '{"a":[1}', "syntax"),
    rej("lone_brace", '{', "syntax"),
    rej("lone_quote_key", '{"', "syntax"),
    rej("backslash_at_end", '{"a":"\\', "syntax"),
    rej("number_then_letter", '{"a":12a}', "syntax"),
]

def build():
    return {
        "version": 1,
        "_comment": "Shared test vectors for the vmlab canonical-JSON/HMAC scheme. Read by Java LabCanonTest and vmlab.py --selftest. Generated by lab_gen_vectors.py; do not edit by hand. Inputs are 'text' (printable ASCII) or 'hex' (arbitrary bytes).",
        "key_b64u": b64u(KEY),
        "prefix_hex": {"cmd": CMD.hex(), "res": RES.hex()},
        "protocol_canonical": PROTO_CANON,
        "accept": ACCEPT,
        "sign": SIGN,
        "verify_bad": VERIFY_BAD,
        "reject": REJECT,
    }

def render(doc):
    """一条向量一行，便于人看和 diff；整体仍是合法 JSON，纯 ASCII。"""
    def one(x): return " " + json.dumps(x, separators=(", ", ": "), ensure_ascii=True)
    out = ["{"]
    keys = list(doc)
    for i, k in enumerate(keys):
        v = doc[k]; comma = "," if i < len(keys) - 1 else ""
        if isinstance(v, list):
            out.append(' %s: [' % json.dumps(k))
            out.extend(" " + one(x) + ("," if j < len(v) - 1 else "") for j, x in enumerate(v))
            out.append(" ]" + comma)
        else:
            out.append(" %s: %s%s" % (json.dumps(k), json.dumps(v, separators=(", ", ": ")), comma))
    out.append("}")
    return ("\n".join(out) + "\n").encode("ascii")

def cross_check(doc):
    """用 vmlab 的实现再算一遍，和手写期望不一致就中止（说明向量或实现有一方错了）。"""
    spec = importlib.util.spec_from_file_location("vmlab", os.path.join(HERE, "vmlab.py"))
    m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
    assert mac(KEY, CMD, PROTO_CANON) == m.PROTOCOL_SIG, "protocol.md 的向量对不上"
    for v in doc["accept"]:
        raw = bytes.fromhex(v["hex"]) if "hex" in v else v["text"].encode()
        assert m.canon(m.strict_loads(raw)).decode() == v["canonical"], v["name"]
    return m

def main():
    doc = build()
    cross_check(doc)
    data = render(doc)
    json.loads(data)                                   # 至少是合法 JSON
    data.decode("ascii")
    if "--check" in sys.argv:
        cur = open(OUT, "rb").read() if os.path.exists(OUT) else b""
        if cur != data:
            print("lab-vectors.json 与生成结果不一致；运行 python3 -I tools/lab_gen_vectors.py 重新生成"); sys.exit(1)
        print("lab-vectors.json 与生成结果一致（%d 条）" % sum(len(v) for v in doc.values() if isinstance(v, list)))
        return
    with open(OUT, "wb") as f: f.write(data)
    print("写入 %s（%d 字节）" % (OUT, len(data)))

if __name__ == "__main__":
    main()
