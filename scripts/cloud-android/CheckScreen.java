import java.io.File;
import javax.imageio.ImageIO;

/** Android のシステムバーだけが描画された起動直後の画面を除外する。 */
class CheckScreen {
    public static void main(String[] args) throws Exception {
        var image = ImageIO.read(new File(args[0]));
        if (image == null || image.getWidth() != 960 || image.getHeight() != 480) {
            throw new IllegalArgumentException("960×480 の画面を取得できませんでした");
        }

        // 画面の外周を除き、背景と文字などの間に十分な明暗差が出るまで待つ。
        final int margin = 80;
        int darkest = 255, lightest = 0;
        for (int y = margin; y < image.getHeight() - margin; y++) {
            for (int x = margin; x < image.getWidth() - margin; x++) {
                int rgb = image.getRGB(x, y);
                int brightness = ((rgb >> 16 & 255) + (rgb >> 8 & 255) + (rgb & 255)) / 3;
                darkest = Math.min(darkest, brightness);
                lightest = Math.max(lightest, brightness);
            }
        }
        if (lightest - darkest < 80) {
            System.exit(2);
        }
    }
}
