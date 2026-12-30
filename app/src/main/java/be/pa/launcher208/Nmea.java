package be.pa.launcher208;

import java.util.Calendar;
import java.util.TimeZone;

/**
 * Lecture des trames NMEA de la puce GPS (texte brut, parfois abîmé).
 * Java pur (aucune dépendance Android) : vérifié aussi sur ordinateur (outils/tests/Fuzz.java).
 */
final class Nmea {
    private Nmea() { }

    /**
     * Trame RMC valable : {heure GPS en ms UTC, vitesse en nœuds}, sinon null.
     * $GPRMC,hhmmss.ss,A,lat,N,lon,E,nœuds,cap,jjmmaa,...*CS (GP, GN, GL, BD... selon les satellites)
     */
    static double[] rmc(String m) {
        try {
            if (m == null || m.length() < 20 || m.charAt(0) != '$' || !m.regionMatches(3, "RMC", 0, 3)) return null;
            int star = m.indexOf('*');
            if (star > 0 && star + 2 < m.length() + 1) {
                // somme de contrôle : une trame abîmée est ignorée
                int cs = 0;
                for (int i = 1; i < star; i++) cs ^= m.charAt(i);
                String hex = m.substring(star + 1, Math.min(m.length(), star + 3)).trim();
                if (hex.length() == 2 && Integer.parseInt(hex, 16) != cs) return null;
            }
            String[] f = (star > 0 ? m.substring(0, star) : m.trim()).split(",", -1);
            if (f.length < 10 || !"A".equals(f[2]) || f[7].isEmpty() || f[1].length() < 6 || f[9].length() != 6) return null;
            double knots = Double.parseDouble(f[7]);
            if (!(knots >= 0 && knots <= 200)) return null; // aussi « NaN » ou « Infinity » écrits dans la trame
            int hh = Integer.parseInt(f[1].substring(0, 2)), mi = Integer.parseInt(f[1].substring(2, 4));
            double ss = Double.parseDouble(f[1].substring(4));
            int dd = Integer.parseInt(f[9].substring(0, 2)), mo = Integer.parseInt(f[9].substring(2, 4));
            int yy = 2000 + Integer.parseInt(f[9].substring(4, 6));
            // heure ou date impossible (le calendrier « déborderait » sur le jour suivant sans rien dire)
            if (hh < 0 || hh > 23 || mi < 0 || mi > 59 || !(ss >= 0 && ss < 61) || dd < 1 || dd > 31 || mo < 1 || mo > 12) return null;
            Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            c.clear();
            c.set(yy, mo - 1, dd, hh, mi, 0);
            return new double[]{c.getTimeInMillis() + Math.round(ss * 1000), knots};
        } catch (Exception e) {
            return null;
        }
    }
}
