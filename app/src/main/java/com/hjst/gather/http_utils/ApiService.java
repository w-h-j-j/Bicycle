package com.hjst.gather.http_utils;


import com.hjst.gather.model.Result;

import java.util.Map;
import retrofit2.Call;
import retrofit2.http.Body;
import retrofit2.http.POST;

public interface ApiService {
    @POST("/api/device/report")
    Call<Result<Object>> report(@Body Map<String, Object> body);
}