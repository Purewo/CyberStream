package com.purewo.cyberstream.player;

import static org.junit.Assert.assertEquals;

import java.io.File;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public class PlayerControlsLayoutTest {
    @Test public void landscape() throws Exception {
        Element bottom = verifyControls("layout");
        byId(byId(bottom, "exo_time"), "exo_progress");
        byId(bottom, "exo_play_pause");
        verifySourceNextToSettings(bottom);
    }

    @Test public void portrait() throws Exception {
        byId(verifyControls("layout-port"), "exo_progress");
        var builder = DocumentBuilderFactory.newInstance().newDocumentBuilder();
        verifySourceNextToSettings(
            builder.parse(new File("src/main/res/layout-port/activity_player.xml")).getDocumentElement());
    }

    /** 播放源按钮紧邻设置按钮，且与其他控制按钮处于同一行，不会互相遮挡。 */
    private void verifySourceNextToSettings(Element parent) {
        Element source = byId(parent, "play_source_button");
        Node next = source.getNextSibling();
        while (!(next instanceof Element)) next = next.getNextSibling();
        assertEquals("@+id/settings_button", ((Element) next).getAttribute("android:id"));
        assertEquals("LinearLayout", source.getParentNode().getNodeName());
        assertEquals("", source.getAttribute("android:visibility"));
        assertEquals(source.getParentNode(), byId(parent, "subtitle_button").getParentNode());
        assertEquals(source.getParentNode(), byId(parent, "orientation_button").getParentNode());
    }

    private Element verifyControls(String folder) throws Exception {
        File dir = new File("src/main/res", folder);
        var builder = DocumentBuilderFactory.newInstance().newDocumentBuilder();
        Element activity = builder.parse(new File(dir, "activity_player.xml")).getDocumentElement();
        Element player = byId(activity, "media_player_view");
        assertEquals("false", player.getAttribute("app:animation_enabled"));
        assertEquals("3000", player.getAttribute("app:show_timeout"));
        assertEquals("@layout/cyber_player_controls", player.getAttribute("app:controller_layout_id"));
        Element root = builder.parse(new File(dir, "cyber_player_controls.xml")).getDocumentElement();
        byId(root, "top_actions");
        byId(root, "controls_gradient_top");
        byId(root, "controls_gradient_bottom");
        Element bottom = byId(root, "exo_bottom_bar");
        byId(bottom, "exo_position");
        byId(bottom, "exo_duration");
        return bottom;
    }

    private Element byId(Element parent, String id) {
        NodeList children = parent.getElementsByTagName("*");
        for (int i = 0; i < children.getLength(); i++) {
            Element child = (Element) children.item(i);
            if (child.getAttribute("android:id").endsWith("/" + id)) return child;
        }
        throw new AssertionError("Missing descendant " + id);
    }
}
