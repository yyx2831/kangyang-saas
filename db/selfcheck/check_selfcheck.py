#!/usr/bin/env python3
"""判定 selfcheck_l0_l1a.sql 的 mysql -t 输出。
用法：python3 check_selfcheck.py sc.txt
R1/R2/R3/R5/R6 出现违规行即失败；R0/R7/R8/R9 同一行内数字须成对相等（val vs expected）。
"""
import re
import sys

RE_VIOLATION = re.compile(r'R[12356]_')
ASSERTS = [('R0_table_count', 1), ('R7_sub_active', 1), ('R8_ptg_revoke', 2), ('R9_l1b_bare_keys', 2)]


def main(path):
    txt = open(path, encoding='utf-8', errors='replace').read()
    bad = False
    for line in txt.splitlines():
        if RE_VIOLATION.search(line):
            print('违规行:', line)
            bad = True
    for name, pairs in ASSERTS:
        hit = [l for l in txt.splitlines() if name in l]
        if not hit:
            print('断言缺失:', name)
            bad = True
            continue
        cells = [c.strip() for c in hit[0].split('|')][1:-1]
        nums = []
        for c in cells[1:]:
            if re.fullmatch(r'\d+', c):
                nums.append(int(c))
            else:
                break
        if len(nums) != pairs * 2 or any(nums[i] != nums[i + 1] for i in range(0, len(nums), 2)):
            print('断言失败:', name, nums)
            bad = True
        else:
            print('断言通过:', name, '/'.join(map(str, nums)))
    print('FAIL' if bad else 'ok')
    return 1 if bad else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1]))
