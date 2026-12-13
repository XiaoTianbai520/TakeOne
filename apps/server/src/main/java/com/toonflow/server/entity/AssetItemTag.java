package com.toonflow.server.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("asset_item_tag")
public class AssetItemTag {
    @TableField("asset_id")
    private String assetId;
    @TableField("tag_id")
    private String tagId;

    public AssetItemTag() {
    }

    public AssetItemTag(String assetId, String tagId) {
        this.assetId = assetId;
        this.tagId = tagId;
    }

    public String getAssetId() {
        return assetId;
    }

    public void setAssetId(String assetId) {
        this.assetId = assetId;
    }

    public String getTagId() {
        return tagId;
    }

    public void setTagId(String tagId) {
        this.tagId = tagId;
    }
}
