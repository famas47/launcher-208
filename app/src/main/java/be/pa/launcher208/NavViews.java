package be.pa.launcher208;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** Dessins de la navigation : flèche de la prochaine manœuvre et panneau de limitation de vitesse. */
final class NavViews {
    private NavViews() { }

    /** Flèche blanche de la prochaine manœuvre (virage, rond-point, demi-tour, arrivée). */
    /** Arc sous la vitesse : il se remplit avec elle ; un repère montre la limitation. */
    static final class Gauge extends View {
        private static final float MAX = 150;
        private float shown;
        private int speed, limit, color;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();

        Gauge(Context c) {
            super(c);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
        }

        void set(int speed, int limit, int color) {
            if (speed < 0) speed = 0;
            if (speed == this.speed && limit == this.limit && color == this.color) return;
            this.speed = speed;
            this.limit = limit;
            this.color = color;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            // rattrape la vitesse en douceur, en quelques étapes : la vue 3D garde toute la puce pour elle
            shown += (speed - shown) * 0.5f;
            if (Math.abs(speed - shown) < 0.4f) shown = speed;
            float w = getWidth(), h = getHeight(), sw = U.f(7), r = (w * w / 4 + (h - 2 * sw) * (h - 2 * sw)) / (2 * (h - 2 * sw));
            float half = (float) Math.toDegrees(Math.asin(Math.min(1, (w / 2 - sw) / r))), cy = h - sw - r;
            box.set(w / 2 - r, cy - r, w / 2 + r, cy + r);
            p.setStrokeWidth(sw);
            p.setColor(MiniMap.night() ? 0x38FFFFFF : 0x26000000);
            c.drawArc(box, 90 + half, -2 * half, false, p);
            p.setColor(color);
            float k = Math.min(1, shown / MAX);
            if (k > 0.004f) c.drawArc(box, 90 + half, -2 * half * k, false, p);
            if (limit > 0 && limit <= MAX) {
                p.setColor(0xFFE0303A);
                p.setStrokeWidth(sw * 1.7f);
                c.drawArc(box, 90 + half - 2 * half * limit / MAX, 0.05f, false, p);
            }
            if (shown != speed) postInvalidateDelayed(66);
        }
    }

    /** Trajet : la part déjà faite, en couleur. */
    static final class Progress extends View {
        private float part = -1;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();

        Progress(Context c) { super(c); }

        void set(double done) {
            float x = (float) Math.max(0, Math.min(1, done));
            if (Math.abs(x - part) < 0.002f) return;
            part = x;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            p.setColor(MiniMap.night() ? 0x33FFFFFF : 0x22000000);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, h / 2, h / 2, p);
            p.setColor(0xFF2F6BFF);
            r.set(0, 0, Math.max(h, w * Math.max(0, part)), h);
            c.drawRoundRect(r, h / 2, h / 2, p);
        }
    }

    /** Les bandes avant le carrefour : celles à prendre bien visibles, les autres effacées. */
    static final class LaneRow extends View {
        private Guide.Lane lane;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), dash = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path(), head = new Path();

        LaneRow(Context c) {
            super(c);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            dash.setStyle(Paint.Style.STROKE);
            dash.setStrokeWidth(U.f(1.5f));
            dash.setPathEffect(new android.graphics.DashPathEffect(new float[]{U.f(6), U.f(5)}, 0));
        }

        void set(Guide.Lane l) {
            if (l == lane) return;
            boolean size = l != null && (lane == null || lane.ok.length != l.ok.length);
            lane = l;
            setVisibility(l == null ? GONE : VISIBLE);
            if (l != null) setContentDescription(l.toString());
            if (size) requestLayout();
            invalidate();
        }

        private float step() { return U.f(lane != null && lane.ok.length > 6 ? 34 : 42); }

        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(lane == null ? 0 : Math.round(step() * lane.ok.length), MeasureSpec.getSize(h));
        }

        @Override protected void onDraw(Canvas c) {
            if (lane == null) return;
            float w = step(), h = getHeight();
            dash.setColor(Pal.night ? 0x59FFFFFF : 0x40000000);
            for (int i = 0; i < lane.ok.length; i++) {
                if (i > 0) { path.reset(); path.moveTo(i * w, h * 0.06f); path.lineTo(i * w, h * 0.94f); c.drawPath(path, dash); }
                p.setColor(lane.ok[i] ? (Pal.night ? 0xFF5B9BFF : 0xFF2563EB) : (Pal.night ? 0x52FFFFFF : 0x40000000));
                int t = lane.turns[i] & 7;
                if (t == 0) t = Lanes.THROUGH;
                float x = (i + 0.5f) * w, s = h / 40f;
                boolean l = (t & Lanes.LEFT) != 0, r = (t & Lanes.RIGHT) != 0, up = (t & Lanes.THROUGH) != 0;
                if (l != r) x += (l ? 5 : -5) * s; // la flèche entière reste au milieu de sa bande
                // un seul tracé par bande : pas de tache là où les traits semi-transparents se croisent
                path.reset();
                head.reset();
                if (up) { path.moveTo(x, h - 5 * s); path.lineTo(x, 12 * s); tip(x, 4 * s, 0, -1, s); }
                for (int k = -1; k <= 1; k += 2) {
                    if (k < 0 ? !l : !r) continue;
                    float y = up ? 24 * s : 14 * s;
                    path.moveTo(x, h - 5 * s);
                    path.lineTo(x, y + 6 * s);
                    path.quadTo(x, y, x + k * 6 * s, y);
                    path.lineTo(x + k * 8 * s, y);
                    tip(x + k * 16 * s, y, k, 0, s);
                }
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(4.2f * s);
                c.drawPath(path, p);
                p.setStyle(Paint.Style.FILL);
                c.drawPath(head, p);
            }
        }

        /** Pointe pleine en (x, y), dans la direction (dx, dy). */
        private void tip(float x, float y, float dx, float dy, float s) {
            float bx = x - dx * 9 * s, by = y - dy * 9 * s;
            head.moveTo(x, y);
            head.lineTo(bx - dy * 6.5f * s, by + dx * 6.5f * s);
            head.lineTo(bx + dy * 6.5f * s, by - dx * 6.5f * s);
            head.close();
        }
    }

    static final class Arrow extends View {
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private String action = "droit";
        private double angle;
        private int exit;

        Arrow(Context c) {
            super(c);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            stroke.setColor(0xFFFFFFFF);
            fill.setColor(0xFFFFFFFF);
            fill.setTextAlign(Paint.Align.CENTER);
            fill.setTypeface(U.tf(700));
        }

        void set(String action, double angle, int exit) {
            if (action.equals(this.action) && Math.abs(angle - this.angle) < 1 && exit == this.exit) return;
            this.action = action;
            this.angle = angle;
            this.exit = exit;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), s = Math.min(w, h);
            float cx = w / 2, sw = s * 0.11f;
            stroke.setStrokeWidth(sw);
            path.reset();
            if (action.equals("arrivee")) {
                // repère d'arrivée : cercle et pointe
                float r = s * 0.2f, cy = h * 0.4f;
                path.moveTo(cx, h * 0.84f);
                path.lineTo(cx - r * 0.9f, cy + r * 0.45f);
                path.addCircle(cx, cy, r, Path.Direction.CW);
                c.drawPath(path, fill);
                Paint hole = new Paint(Paint.ANTI_ALIAS_FLAG);
                hole.setColor(0xFF2563EB);
                c.drawCircle(cx, cy, r * 0.42f, hole);
                return;
            }
            if (action.startsWith("rp")) {
                // rond-point : anneau, entrée en bas, sortie vers sa direction, numéro au centre
                float r = s * 0.2f, cy = h * 0.47f;
                c.drawCircle(cx, cy, r, stroke);
                c.drawLine(cx, h * 0.9f, cx, cy + r, stroke);
                double a = Math.toRadians(angle);
                float ex = cx + (float) Math.sin(a) * r, ey = cy - (float) Math.cos(a) * r;
                float tx = cx + (float) Math.sin(a) * r * 2.1f, ty = cy - (float) Math.cos(a) * r * 2.1f;
                c.drawLine(ex, ey, tx, ty, stroke);
                head(c, tx, ty, a, s);
                fill.setTextSize(s * 0.24f);
                c.drawText(String.valueOf(Math.max(1, exit)), cx, cy + s * 0.085f, fill);
                return;
            }
            if (action.equals("demi_tour")) {
                float x1 = cx + s * 0.16f, x2 = cx - s * 0.16f, top = h * 0.32f;
                path.moveTo(x1, h * 0.86f);
                path.lineTo(x1, top);
                path.arcTo(new RectF(x2, top - s * 0.16f, x1, top + s * 0.16f), 0, -180);
                path.lineTo(x2, h * 0.62f);
                c.drawPath(path, stroke);
                head(c, x2, h * 0.66f, Math.PI, s);
                return;
            }
            // virage : tige depuis le bas, puis branche dans la direction du virage
            double a = Math.toRadians(Math.max(-160, Math.min(160, angle)));
            if (action.equals("droit")) a = 0;
            float jx = cx, jy = h * 0.56f;
            float len = s * 0.34f;
            float ex = jx + (float) Math.sin(a) * len, ey = jy - (float) Math.cos(a) * len;
            path.moveTo(cx, h * 0.9f);
            path.lineTo(jx, jy);
            path.lineTo(ex, ey);
            c.drawPath(path, stroke);
            head(c, ex, ey, a, s);
        }

        /** Pointe de flèche à (x, y), dans la direction a (radians, 0 = vers le haut). */
        private void head(Canvas c, float x, float y, double a, float s) {
            float l = s * 0.2f, wd = s * 0.17f;
            float dx = (float) Math.sin(a), dy = -(float) Math.cos(a);
            Path p = new Path();
            p.moveTo(x + dx * l * 0.55f, y + dy * l * 0.55f);
            p.lineTo(x - dx * l * 0.45f - dy * wd, y - dy * l * 0.45f + dx * wd);
            p.lineTo(x - dx * l * 0.45f + dy * wd, y - dy * l * 0.45f - dx * wd);
            p.close();
            c.drawPath(p, fill);
        }
    }

    /** Panneau rond de limitation de vitesse (bord rouge, chiffre noir). */
    static final class Sign extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int kmh;

        Sign(Context c) {
            super(c);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(U.tf(700));
            setContentDescription("Limitation de vitesse");
        }

        void set(int kmh) {
            if (kmh == this.kmh) return;
            this.kmh = kmh;
            setVisibility(kmh > 0 ? VISIBLE : GONE);
            setContentDescription("Limitation : " + kmh + " km/h");
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight()), cx = getWidth() / 2f, cy = getHeight() / 2f, r = s / 2f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFD7262B);
            c.drawCircle(cx, cy, r, p);
            p.setColor(0xFFFFFFFF);
            c.drawCircle(cx, cy, r * 0.76f, p);
            p.setColor(0xFF111111);
            String t = String.valueOf(kmh);
            p.setTextSize(r * (t.length() >= 3 ? 0.78f : 0.95f));
            c.drawText(t, cx, cy - (p.descent() + p.ascent()) / 2, p);
        }
    }
}
