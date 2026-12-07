package com.linkmind.health;

import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

public interface HealthMapper {
    @Select("SELECT 1")
    @Options(timeout = 2)
    int selectOne();
}
