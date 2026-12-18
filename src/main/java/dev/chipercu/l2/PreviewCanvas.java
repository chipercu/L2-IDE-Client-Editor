package dev.chipercu.l2;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** UI state lives on the EDT. At most one frame is in flight, even during a fast drag. */
final class PreviewCanvas extends JPanel {
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "L2 preview rasterizer");
        thread.setDaemon(true);
        return thread;
    });
    private BufferedImage picture, frame;
    private MeshRenderer renderer;
    private PreviewGlb.Clip clip;
    private float pitch, yaw, zoom, time;
    private int dx, dy, generation;
    private boolean wire, skeleton, busy, dirty;
    private String message = "Откройте пакет UE2, папку клиента или manifest.json";

    PreviewCanvas() {
        setPreferredSize(new Dimension(640, 440));
        setMinimumSize(new Dimension(260, 180));
        MouseAdapter mouse = new MouseAdapter() {
            int x, y;
            @Override public void mousePressed(MouseEvent e) { x = e.getX(); y = e.getY(); }
            @Override public void mouseClicked(MouseEvent e) { if (e.getClickCount() == 2) reset(); }
            @Override public void mouseDragged(MouseEvent e) {
                if (renderer != null && SwingUtilities.isLeftMouseButton(e)) {
                    yaw += (e.getX()-x)*.012f;
                    pitch += (e.getY()-y)*.012f;
                } else {
                    dx += e.getX()-x;
                    dy += e.getY()-y;
                }
                x = e.getX();
                y = e.getY();
                refresh();
            }
            @Override public void mouseWheelMoved(MouseWheelEvent e) {
                zoom = Math.max(.05f, Math.min(20f, zoom * (float)Math.pow(1.15, -e.getPreciseWheelRotation())));
                refresh();
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
        addMouseWheelListener(mouse);
        addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) { refresh(); }
        });
    }

    void clear(String title) {
        generation++;
        picture = frame = null;
        renderer = null;
        clip = null;
        message = title;
        reset();
    }

    void show(AssetCatalog.Preview scene, PreviewGlb.Clip next) {
        clear("");
        picture = scene.image();
        clip = next;
        if (scene.mesh() != null) renderer = new MeshRenderer(scene, next);
        refresh();
    }

    void reset() {
        dx = dy = 0;
        pitch = .22f;
        yaw = .55f;
        zoom = 1;
        refresh();
    }

    void setTime(float seconds) { time = seconds; refresh(); }
    void options(boolean lines, boolean bones) { wire = lines; skeleton = bones; refresh(); }
    void stop() { generation++; worker.shutdownNow(); }

    private void refresh() {
        repaint();
        if (renderer == null || getWidth() < 2 || getHeight() < 2 || worker.isShutdown()) return;
        if (busy) { dirty = true; return; }
        busy = true;
        dirty = false;
        var current = renderer;
        var motion = clip;
        float factor = Math.min(1f, 1100f / Math.max(getWidth(), getHeight()));
        int w = Math.max(1, (int)(getWidth()*factor)), h = Math.max(1, (int)(getHeight()*factor));
        float a = yaw, b = pitch, z = zoom, seconds = time;
        boolean lines = wire, bones = skeleton;
        int id = generation;
        worker.execute(() -> {
            try {
                var result = current.render(w, h, a, b, z, lines, bones, motion, seconds);
                SwingUtilities.invokeLater(() -> {
                    busy = false;
                    if (id == generation) { frame = result; repaint(); }
                    if (dirty) refresh();
                });
            } catch (RuntimeException ex) {
                SwingUtilities.invokeLater(() -> {
                    busy = false;
                    if (id == generation) clear(ex.toString());
                    else if (dirty) refresh();
                });
            }
        });
    }

    @Override protected void paintComponent(Graphics graphics) {
        super.paintComponent(graphics);
        Graphics2D g = (Graphics2D)graphics.create();
        int w = getWidth(), h = getHeight();
        g.setPaint(new GradientPaint(0, 0, new Color(0x283341), 0, h, new Color(0x121820)));
        g.fillRect(0, 0, w, h);
        if (picture != null) {
            float scale = zoom * .95f * Math.min((float)w / picture.getWidth(), (float)h / picture.getHeight());
            int iw = Math.max(1, Math.round(scale*picture.getWidth()));
            int ih = Math.max(1, Math.round(scale*picture.getHeight()));
            int ox = (w-iw)/2+dx, oy = (h-ih)/2+dy;
            g.clipRect(ox, oy, iw, ih);
            Color dark = new Color(0x48515b), light = new Color(0x697581);
            for (int y = 0; y < h; y += 14) for (int x = 0; x < w; x += 14) {
                g.setColor(((x/14+y/14) & 1) == 0 ? dark : light);
                g.fillRect(x,y,14,14);
            }
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, scale > 2 ?
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR : RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(picture, ox, oy, iw, ih, null);
        } else if (frame != null) g.drawImage(frame, dx, dy, w, h, null);
        else {
            g.setColor(new Color(0xb8c9d9));
            g.drawString(message, Math.max(14, (w-g.getFontMetrics().stringWidth(message))/2), h/2);
        }
        g.dispose();
    }
}
