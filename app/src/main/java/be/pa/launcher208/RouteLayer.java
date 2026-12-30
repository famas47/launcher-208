package be.pa.launcher208;

import org.mapsforge.core.graphics.Canvas;
import org.mapsforge.core.graphics.GraphicFactory;
import org.mapsforge.core.graphics.Paint;
import org.mapsforge.core.graphics.Path;
import org.mapsforge.core.model.BoundingBox;
import org.mapsforge.core.model.Point;
import org.mapsforge.core.model.Rotation;
import org.mapsforge.core.util.MercatorProjection;
import org.mapsforge.map.layer.Layer;

/**
 * Ligne bleue de l'itinéraire, qui s'efface derrière la voiture : elle commence toujours à la voiture affichée.
 *
 * Le début n'avance que vers l'avant, jusqu'au point de l'itinéraire le plus proche de la voiture (30 m au plus,
 * dans le même sens qu'elle) : un aller-retour sur la même route ou un GPS qui se décale ne le font pas reculer.
 * Si la voiture quitte l'itinéraire, la ligne reste comme elle est jusqu'au nouveau calcul.
 *
 * La carte est dessinée par un autre fil que l'écran : l'état est un objet qu'on remplace d'un coup (jamais
 * modifié), pour qu'un dessin ne voie jamais une ligne à moitié changée.
 */
final class RouteLayer extends Layer {
    private final GraphicFactory gf;
    private final Paint paint;
    private final RouteCut cut = new RouteCut();

    RouteLayer(Paint paint, GraphicFactory gf) {
        this.paint = paint;
        this.gf = gf;
    }

    /** Nouvel itinéraire (ou aucun si r est null) : ligne entière, depuis le départ. */
    void set(Router.Route r) {
        cut.set(r);
        requestRedraw();
    }

    double cutAlong() { return cut.cutAlong(); }

    boolean cut(double lat, double lon, double head, int hint) { return cut.cut(lat, lon, head, hint); }

    @Override
    public void draw(BoundingBox bb, byte zoomLevel, Canvas canvas, Point topLeft, Rotation rotation) {
        RouteCut.State s = cut.state;
        if (s == null || paint == null) return;
        long mapSize = MercatorProjection.getMapSize(zoomLevel, displayModel.getTileSize());
        int i0 = s.cutI;
        double sLat = s.lat[i0] + s.cutT * (s.lat[i0 + 1] - s.lat[i0]);
        double sLon = s.lon[i0] + s.cutT * (s.lon[i0 + 1] - s.lon[i0]);
        float x = (float) (MercatorProjection.longitudeToPixelX(sLon, mapSize) - topLeft.x);
        float y = (float) (MercatorProjection.latitudeToPixelY(sLat, mapSize) - topLeft.y);
        Path path = gf.createPath();
        path.moveTo(x, y);
        float px = x, py = y;
        int n = s.lat.length;
        for (int i = i0 + 1; i < n; i++) {
            x = (float) (MercatorProjection.longitudeToPixelX(s.lon[i], mapSize) - topLeft.x);
            y = (float) (MercatorProjection.latitudeToPixelY(s.lat[i], mapSize) - topLeft.y);
            // points à moins d'un demi-pixel du précédent : invisibles, on les saute (sauf le dernier)
            if (i < n - 1 && Math.abs(x - px) < 0.5f && Math.abs(y - py) < 0.5f) continue;
            path.lineTo(x, y);
            px = x;
            py = y;
        }
        canvas.drawPath(path, paint);
    }
}
