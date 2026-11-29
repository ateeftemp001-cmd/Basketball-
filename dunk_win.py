import io
import subprocess
import time
import numpy as np
from PIL import Image

BOMB_MARGIN = 110
DROP_GAP = 90  # Ball ke kitna neeche se line shuru karni hai

def grab_screen():
    raw = subprocess.check_output(["adb", "exec-out", "screencap", "-p"])
    img = Image.open(io.BytesIO(raw)).convert("RGB")
    return np.asarray(img)

def find_objects(arr):
    h, w, _ = arr.shape
    min_y, max_y = int(h * 0.17), int(h * 0.87)
    step = 6
    sub = arr[min_y:max_y:step, 24:w-24:step].astype(np.int16)

    # Top-left score HUD mask (0 / 150)
    sh, sw, _ = sub.shape
    sub[:int(sh * 0.12), :int(sw * 0.30)] = 255

    r, g, b = sub[:, :, 0], sub[:, :, 1], sub[:, :, 2]

    # Pure orange ball & hoop rim
    orange_mask = (r > 175) & (g >= 45) & (g <= 165) & (b < 105) & ((r - g) > 55) & ((r - b) > 95)
    oy, ox = np.where(orange_mask)

    ball = None
    hoops = []
    if len(ox) > 0:
        pts = sorted(zip(ox * step + 24, oy * step + min_y), key=lambda p: p[1])
        clusters = []
        for x, y in pts:
            placed = False
            for c in clusters:
                if abs(x - c["cx"]) <= 115 and abs(y - c["cy"]) <= 28:
                    c["xs"].append(x)
                    c["ys"].append(y)
                    c["cx"] = sum(c["xs"]) / len(c["xs"])
                    c["cy"] = sum(c["ys"]) / len(c["ys"])
                    placed = True
                    break
            if not placed:
                clusters.append({"xs": [x], "ys": [y], "cx": float(x), "cy": float(y)})

        for c in clusters:
            if len(c["xs"]) < 3:
                continue
            sx = max(c["xs"]) - min(c["xs"])
            sy = max(c["ys"]) - min(c["ys"])
            if 20 <= sx <= 85 and 18 <= sy <= 85:
                if ball is None or c["cy"] < ball[1]:
                    ball = (c["cx"], c["cy"])
            elif 95 <= sx <= 320 and 8 <= sy <= 75:
                hoops.append((c["cx"], c["cy"]))

    next_hoop = None
    if ball and hoops:
        below = [hp for hp in hoops if hp[1] > ball[1] + 65]
        if below:
            next_hoop = min(below, key=lambda hp: hp[1])

    # Dark charcoal bombs
    dark_mask = (r < 72) & (g < 78) & (b < 84)
    by, bx = np.where(dark_mask)
    bombs = []
    if len(bx) > 0:
        bclusters = []
        for x, y in zip(bx * step + 24, by * step + min_y):
            placed = False
            for c in bclusters:
                if abs(x - c["cx"]) <= 50 and abs(y - c["cy"]) <= 45:
                    c["xs"].append(x)
                    c["ys"].append(y)
                    c["cx"] = sum(c["xs"]) / len(c["xs"])
                    c["cy"] = sum(c["ys"]) / len(c["ys"])
                    placed = True
                    break
            if not placed:
                bclusters.append({"xs": [x], "ys": [y], "cx": float(x), "cy": float(y)})
        for c in bclusters:
            if len(c["xs"]) >= 5:
                sx = max(c["xs"]) - min(c["xs"])
                sy = max(c["ys"]) - min(c["ys"])
                if 28 <= sx <= 105 and 28 <= sy <= 105 and 0.65 <= (sx / max(sy, 1)) <= 1.45:
                    bombs.append((c["cx"], c["cy"]))

    return ball, next_hoop, bombs, w

def dist_to_seg(px, py, x1, y1, x2, y2):
    dx, dy = x2 - x1, y2 - y1
    l2 = dx * dx + dy * dy
    if l2 < 1:
        return ((px - x1)**2 + (py - y1)**2) ** 0.5
    t = max(0.0, min(1.0, ((px - x1) * dx + (py - y1) * dy) / l2))
    return ((px - (x1 + t * dx))**2 + (py - (y1 + t * dy))**2) ** 0.5

def draw_curved_ramp(points):
    # Single continuous touch gesture (DOWN -> MOVE -> UP) so ball stays frozen while curving
    cmds = [f"input motionevent DOWN {int(points[0][0])} {int(points[0][1])}"]
    for i in range(len(points) - 1):
        x1, y1 = points[i]
        x2, y2 = points[i + 1]
        for s in range(1, 6):
            t = s / 5.0
            cmds.append(f"input motionevent MOVE {int(x1 + (x2 - x1) * t)} {int(y1 + (y2 - y1) * t)}")
    cmds.append(f"input motionevent UP {int(points[-1][0])} {int(points[-1][1])}")
    subprocess.run(["adb", "shell", " && ".join(cmds)], stdout=subprocess.DEVNULL)

print("Dunk Flow ADB Auto-Solver Running... (Ctrl+C to stop)")
while True:
    try:
        frame = grab_screen()
        ball, hoop, bombs, w = find_objects(frame)
        if ball and hoop:
            start = (ball[0], min(ball[1] + DROP_GAP, hoop[1] - 38))
            end = (hoop[0], hoop[1] - 24)
            blocker = next((b for b in bombs if start[1] - 25 <= b[1] <= end[1] + 35 and dist_to_seg(b[0], b[1], *start, *end) < BOMB_MARGIN), None)
            if blocker:
                lx = max(55.0, blocker[0] - BOMB_MARGIN - 16)
                rx = min(w - 55.0, blocker[0] + BOMB_MARGIN + 16)
                sx = rx if abs(rx - blocker[0]) >= abs(blocker[0] - lx) else lx
                mid = (sx, (start[1] + end[1]) * 0.5)
                route = [start, mid, end]
            else:
                route = [start, end]
            print(f"Shot -> Ball:{int(ball[0])},{int(ball[1])} Hoop:{int(hoop[0])},{int(hoop[1])}")
            draw_curved_ramp(route)
            time.sleep(0.85)
        else:
            time.sleep(0.15)
    except KeyboardInterrupt:
        break
