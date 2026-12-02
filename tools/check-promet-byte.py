#!/usr/bin/env python3
"""容量制御モード（format=prometbyte）の出力 trace.json を検査し、集計する。

使い方:
    python tools/check-promet-byte.py <trace.json> [--v1 <promet の trace.json>] [--ignore-seqnum] [--json]

検査する内容（1つでも違反があれば終了コード 1）:
    - ヘッダ: format が promet-byte、version / capacity / compress があること
    - 一覧の有無と順序: compress フラグどおりに methods / objects があり、methods → objects → events の順
    - 容量: ファイルサイズ <= capacity（固定費だけで超える場合は警告として扱い、別に数える）
    - 参照: m がすべて methods に、value の id がすべて objects に存在する。objects に参照されない行がない
    - 件数: freq >= record、value / seqnum / thread の長さ = record、record = 0 なら配列を書かない
    - seqnum: ファイル全体で重複がない。各イベント種類の中では昇順（古い順）

--v1 を指定すると、promet（v1 形式）の出力と内容を比べる。promet-byte の出力をメソッド情報・オブジェクトの
型名と文字列を埋め込んだ形に展開し、同じイベント種類（メタデータが同じもの）の freq / record / value /
seqnum / thread が一致するかを見る。オブジェクトの id は形式ごとに振り方が違うので、型名と文字列だけで比べる。
完全保存（削減なし）のトレースどうしを、同じ決定的なプログラムで記録した場合に使う。
マルチスレッドなどで seqnum の振られ方が実行ごとに変わる場合は --ignore-seqnum を付ける。

集計（評価指標）:
    keep_rate        保存率 = sum(record) / sum(freq)
    complete_kinds   全イベントを残せたイベント種類の数（freq = record）
    lost_kinds       1件も残らなかったイベント種類の数（freq > 0 かつ record = 0）
    file_complete    全イベントを残せたか
    prim / obj / str 型別の保存率（simulate_v3.py と同じ分け方: 文字列を含む種類 = str、
                     valuetype が java.lang.Object = obj、それ以外 = prim）
    util             ファイルサイズ / capacity
"""

import argparse
import json
import sys
from collections import Counter

METHOD_KEYS = ["loadedFrom", "filename", "cname", "mname", "mdesc", "mhash"]


class Checker:
    def __init__(self):
        self.errors = []
        self.warnings = []

    def error(self, msg):
        if len(self.errors) < 50:
            self.errors.append(msg)
        elif len(self.errors) == 50:
            self.errors.append("... (more errors omitted)")

    def warn(self, msg):
        self.warnings.append(msg)


def load(path):
    with open(path, "rb") as f:
        raw = f.read()
    return json.loads(raw.decode("utf-8", errors="replace")), len(raw)


def category(event, objects):
    """simulate_v3.py と同じ分類。残っている値に文字列があれば str。"""
    values = event.get("value", [])
    for v in values:
        if isinstance(v, dict) and "str" in v:
            return "str"
        if objects is not None and isinstance(v, int) and not isinstance(v, bool) \
                and event.get("valuetype") == "java.lang.Object":
            o = objects.get(v)
            if o is not None and "str" in o:
                return "str"
    if event.get("valuetype") == "java.lang.Object":
        return "obj"
    return "prim"


def check(path, c):
    data, size = load(path)
    stats = {"file": path, "bytes": size}

    if data.get("format") != "promet-byte":
        c.error("format is %r, not 'promet-byte'" % data.get("format"))
    for key in ("version", "capacity", "compress"):
        if key not in data:
            c.error("missing header field: %s" % key)
    capacity = data.get("capacity", 0)
    compress = data.get("compress", {})
    cm = bool(compress.get("methods"))
    co = bool(compress.get("objects"))
    stats.update(capacity=capacity, compress_methods=cm, compress_objects=co)

    keys = list(data.keys())
    if ("methods" in data) != cm:
        c.error("methods list presence does not match compress.methods=%s" % cm)
    if ("objects" in data) != co:
        c.error("objects list presence does not match compress.objects=%s" % co)
    order = [k for k in keys if k in ("methods", "objects", "events")]
    expected = [k for k in ("methods", "objects", "events") if k in data]
    if order != expected or (keys and keys[-1] != "events"):
        c.error("lists must be written in the order methods, objects, events: %s" % keys)

    methods = {}
    for m in data.get("methods", []):
        mid = m.get("id")
        if mid in methods:
            c.error("duplicated method id %s" % mid)
        methods[mid] = m
        for k in METHOD_KEYS:
            if k not in m:
                c.error("method %s lacks %s" % (mid, k))

    objects = None
    if co:
        objects = {}
        for o in data.get("objects", []):
            oid = o.get("id")
            if not isinstance(oid, int) or oid < 1:
                c.error("object id must be a positive integer: %r" % oid)
            if oid in objects:
                c.error("duplicated object id %s" % oid)
            objects[oid] = o
            if "type" not in o:
                c.error("object %s lacks type" % oid)

    used_methods = set()
    used_objects = set()
    seqnums = set()
    sum_freq = sum_rec = 0
    complete_kinds = lost_kinds = 0
    by_cat = Counter()
    by_cat_freq = Counter()
    events = data.get("events", [])
    for i, e in enumerate(events):
        where = "events[%d]" % i
        if cm:
            if "m" not in e:
                c.error("%s lacks m" % where)
            elif e["m"] not in methods:
                c.error("%s refers to unknown method %s" % (where, e["m"]))
            else:
                used_methods.add(e["m"])
        freq = e.get("freq", 0)
        rec = e.get("record", 0)
        sum_freq += freq
        sum_rec += rec
        if freq < rec:
            c.error("%s: freq %d < record %d" % (where, freq, rec))
        if freq == rec:
            complete_kinds += 1
        if freq > 0 and rec == 0:
            lost_kinds += 1
        if rec == 0:
            for k in ("value", "seqnum", "thread"):
                if k in e:
                    c.error("%s: record is 0 but %s is written" % (where, k))
        else:
            for k in ("value", "seqnum", "thread"):
                if len(e.get(k, [])) != rec:
                    c.error("%s: length of %s is %d, record is %d" % (where, k, len(e.get(k, [])), rec))
            prev = -1
            for s in e.get("seqnum", []):
                if s in seqnums:
                    c.error("%s: duplicated seqnum %d" % (where, s))
                seqnums.add(s)
                if s <= prev:
                    c.error("%s: seqnums are not in ascending order" % where)
                prev = s
        if co and e.get("valuetype") == "java.lang.Object":
            for v in e.get("value", []):
                if v is None:
                    continue
                if not isinstance(v, int) or isinstance(v, bool):
                    c.error("%s: object value must be an id: %r" % (where, v))
                elif v not in objects:
                    c.error("%s: refers to unknown object %s" % (where, v))
                else:
                    used_objects.add(v)
        cat = category(e, objects)
        by_cat[cat] += rec
        by_cat_freq[cat] += freq

    if cm and set(methods) != used_methods:
        c.error("methods has %d unreferenced entries" % len(set(methods) - used_methods))
    if co and set(objects) != used_objects:
        c.error("objects has %d unreferenced entries" % len(set(objects) - used_objects))

    if capacity and size > capacity:
        c.warn("file size %d exceeds capacity %d (by %d bytes); this is expected only when the fixed cost alone"
               " exceeds the capacity (all records are 0)" % (size, capacity, size - capacity))
        if sum_rec > 0:
            c.error("file size exceeds capacity although records remain")

    stats.update(
        events=len(events), methods=len(methods), objects=len(objects) if objects is not None else None,
        sum_freq=sum_freq, sum_record=sum_rec,
        keep_rate=(sum_rec / sum_freq if sum_freq else 1.0),
        complete_kinds=complete_kinds, lost_kinds=lost_kinds,
        file_complete=(sum_freq == sum_rec), over_capacity=(capacity and size > capacity),
        util=(size / capacity if capacity else None))
    for cat in ("prim", "obj", "str"):
        stats["%s_keep_rate" % cat] = (by_cat[cat] / by_cat_freq[cat]) if by_cat_freq[cat] else None
    return data, stats


def expand(data):
    """promet-byte の出力を、v1 形式と同じ情報を持つイベントの一覧に展開する。オブジェクトの id は落とす。"""
    methods = {m["id"]: m for m in data.get("methods", [])}
    objects = {o["id"]: o for o in data.get("objects", [])} if "objects" in data else None
    result = []
    for e in data.get("events", []):
        n = {}
        if "m" in e:
            m = methods.get(e["m"], {})
            for k in METHOD_KEYS:
                n[k] = m.get(k)
        for k, v in e.items():
            if k == "m":
                continue
            if k == "value" and e.get("valuetype") == "java.lang.Object":
                n[k] = [normalize_object(x, objects) for x in v]
            else:
                n[k] = v
        result.append(n)
    return result


def normalize_object(v, objects):
    if v is None:
        return None
    if isinstance(v, dict):
        return {k: x for k, x in v.items() if k != "id"}
    if objects is not None and v in objects:
        return {k: x for k, x in objects[v].items() if k != "id"}
    return v


def event_key(e):
    return tuple(json.dumps(e.get(k), sort_keys=True, ensure_ascii=False)
                 for k in METHOD_KEYS + ["line", "inst", "event", "attr", "valuetype"])


def compare_v1(data, v1_path, ignore_seqnum, c):
    v1, _ = load(v1_path)
    mine = {}
    for e in expand(data):
        mine.setdefault(event_key(e), []).append(e)
    theirs = {}
    for e in expand(v1):
        theirs.setdefault(event_key(e), []).append(e)
    if set(mine) != set(theirs):
        c.error("v1 comparison: event kinds differ (only in promet-byte: %d, only in v1: %d)"
                % (len(set(mine) - set(theirs)), len(set(theirs) - set(mine))))
    fields = ["freq", "record", "value", "thread"] + ([] if ignore_seqnum else ["seqnum"])
    mismatched = 0
    for key in set(mine) & set(theirs):
        a, b = mine[key], theirs[key]
        if len(a) != len(b):
            mismatched += 1
            continue
        for x, y in zip(a, b):
            if any(x.get(f) != y.get(f) for f in fields):
                mismatched += 1
                if mismatched <= 5:
                    diff = [f for f in fields if x.get(f) != y.get(f)]
                    c.error("v1 comparison: %s %s line %s inst %s differs in %s"
                            % (x.get("cname"), x.get("mname"), x.get("line"), x.get("inst"), diff))
    if mismatched > 5:
        c.error("v1 comparison: %d event kinds differ in total" % mismatched)
    return mismatched


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("trace", help="format=prometbyte が出力した trace.json")
    ap.add_argument("--v1", help="比較する promet（v1 形式）の trace.json")
    ap.add_argument("--ignore-seqnum", action="store_true", help="--v1 の比較で seqnum を比べない")
    ap.add_argument("--json", action="store_true", help="集計結果を JSON で出力する")
    a = ap.parse_args()

    c = Checker()
    data, stats = check(a.trace, c)
    if a.v1:
        stats["v1_mismatched_kinds"] = compare_v1(data, a.v1, a.ignore_seqnum, c)
    stats["errors"] = len(c.errors)

    if a.json:
        print(json.dumps(stats, ensure_ascii=False))
    else:
        for k, v in stats.items():
            if isinstance(v, float):
                v = "%.4f" % v
            print("%-16s: %s" % (k, v))
    for w in c.warnings:
        print("warning: " + w, file=sys.stderr)
    for e in c.errors:
        print("error: " + e, file=sys.stderr)
    if not c.errors:
        print("OK", file=sys.stderr)
    return 1 if c.errors else 0


if __name__ == "__main__":
    sys.exit(main())
